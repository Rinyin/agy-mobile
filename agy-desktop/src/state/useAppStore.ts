import { create } from 'zustand';
import {
  BridgeApiError,
  bridgeClient,
  buildWsUrl,
  formatBridgeErrorMessage,
  isAgyStartingError,
  isUnsupportedEndpointError,
  normalizePermission,
  normalizeSlashCommands,
  type BridgeTarget,
} from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { isSessionUnread } from '../lib/threadStatus';
import type {
  AddMcpServerRequest,
  AgentActivity,
  AgentItem,
  AppPreferences,
  AppPreferencesPatch,
  AttachmentSummary,
  AttentionState,
  BtwCardState,
  ChatItem,
  CheckpointDiffResponse,
  CheckpointInfo,
  CheckpointPhase,
  CheckpointRestoreResponse,
  CommitDiffState,
  ConfigOption,
  ConnectionState,
  ContextUsage,
  CreateWorktreeRequest,
  EventEnvelope,
  FileContentResponse,
  FileTreeEntry,
  GitBranchesResponse,
  GitCheckoutRequest,
  GitCommitRequest,
  GitDiffFile,
  GitDiscardRequest,
  GitLogEntry,
  GitShowResponse,
  GitStageRequest,
  GitStatusResponse,
  IndexedFile,
  LocalBridgeInfo,
  ManagedServer,
  McpServerItem,
  ModalKind,
  ParentSessionBreadcrumb,
  PatchSessionConfigRequest,
  PatchSessionMetaRequest,
  PendingComposerInsert,
  PendingPermission,
  PluginItem,
  ProjectFilesResponse,
  ProjectSummary,
  PromptMode,
  ProxyStatus,
  QueuedPromptItem,
  QuotaSnapshot,
  RecentModelConfig,
  ResolvedTheme,
  RightPaneFilesSubTab,
  RightPaneTab,
  SaveRemoteServerInput,
  SessionConfigOptions,
  SessionMetrics,
  SessionSearchResponse,
  SessionSummary,
  SlashCommandItem,
  StagedAttachment,
  ThemeMode,
  ToastNotice,
  UnsupportedServerCapabilities,
  UpdateProxyRequest,
  WindowsProxyStatus,
  WorktreeInfo,
} from '../types/models';
import { inferImageMimeFromName, isImageFile } from '../utils/clipboardPaste';
import { parseUnifiedDiff } from '../utils/diffParser';
import {
  classifyMarkdownHref,
  findProjectIdForCwd,
  resolveFileLink,
  type FileLineRange,
} from '../utils/fileLinkResolver';
import {
  MAX_AUTO_DRAIN_ATTEMPTS,
  clearComposerDraft,
  composerThreadKey,
  computeAutoDrainDelayMs,
  loadPersistedQueues,
  reorderQueueList,
  savePersistedQueues,
  withPreEditDraft,
  type LocalQueuedPrompt,
} from '../lib/composerDraftStore';
import { isBlockedLogoutPrompt, toIndexedFile } from '../lib/mentionSearch';
import { loadSoundCueEnabled, playCue, saveSoundCueEnabled } from '../lib/soundCue';
import {
  deriveSessionWorktreePath,
  formatWorktreeSlug,
  normalizePathSlashes,
  resolveEffectiveWorktreePath,
} from '../lib/worktreePath';
import { isForbiddenGeminiPath } from '../utils/pairing';
import { IncrementalChatAccumulator, type OptimisticUserMessage } from './chatAccumulator';
import { collectChildSessionIds } from './childSessions';

export { deriveSessionWorktreePath, formatWorktreeSlug, resolveEffectiveWorktreePath };

type DemoFixturesModule = typeof import('./demoFixtures');
let demoFixturesCache: DemoFixturesModule | null = null;
let demoFixturesPromise: Promise<DemoFixturesModule> | null = null;

async function loadDemoFixtures(): Promise<DemoFixturesModule> {
  if (demoFixturesCache) return demoFixturesCache;
  if (!demoFixturesPromise) {
    demoFixturesPromise = import('./demoFixtures')
      .then((mod) => {
        demoFixturesCache = mod;
        return mod;
      })
      .catch((err) => {
        demoFixturesPromise = null;
        throw err;
      });
  }
  return demoFixturesPromise;
}
import { StreamBatcher } from './streamBatcher';
import {
  type ChildSessionRegistry,
  loadChildSessionRegistry,
  registerChildSession,
  saveChildSessionRegistry,
} from './childSessions';

/** Subagent / Swarm-worker transcript shown inside the right Swarm panel (no main-canvas navigation). */
export interface ChildInspectorState {
  serverId: string;
  parentSessionId: string;
  sessionId: string;
  title: string;
  role?: string;
  loading: boolean;
  error: string | null;
}

export interface PendingDraftMessage {
  serverId: string;
  localId: string;
  text: string;
  attachments: AttachmentSummary[];
  timestamp: string;
}

export const PROJECT_FILTER_ALL = '__all__';
export const PROJECT_FILTER_NONE = '__none__';
export const LAST_PROJECT_STORAGE_KEY = 'agy-desktop-last-project-v1';
export const LAST_MODEL_CONFIG_STORAGE_KEY = 'agy-desktop-last-model-config-v1';
export const CONFIG_TEMPLATE_STORAGE_KEY = 'tern:config-template:v1';
export const MAX_PERSISTED_CONFIG_TEMPLATES = 20;
export const COMMANDS_TEMPLATE_STORAGE_KEY = 'tern:commands-template:v1';
export const MAX_PERSISTED_COMMANDS_TEMPLATES = 20;
export const DB_EPOCH_STORAGE_KEY = 'tern:db-epoch:v1';
export const DRAFT_PREWARM_DEBOUNCE_MS = 300;
const AGY_READY_POLL_MS = 2500;
const TOKEN_ROTATED_REMOTE_MESSAGE = '认证令牌已轮换，请重新配对';

export const MODEL_CONFIG_KEYS = ['model'] as const;
export const THINKING_CONFIG_KEYS = [
  'thought_level',
  'thinking_level',
  'thinking',
  'reasoning_effort',
  'thinking_budget',
] as const;

export function findConfigOptionByKeys(
  config: SessionConfigOptions | null | undefined,
  keys: readonly string[]
): ConfigOption | null {
  if (!config || !Array.isArray(config.config_options)) return null;
  const set = new Set(keys.map((k) => k.toLowerCase()));
  return (
    config.config_options.find(
      (c) => set.has((c.category || '').toLowerCase()) || set.has((c.id || '').toLowerCase())
    ) ?? null
  );
}

export function findModelConfigOption(
  config: SessionConfigOptions | null | undefined
): ConfigOption | null {
  return findConfigOptionByKeys(config, MODEL_CONFIG_KEYS);
}

export function findThinkingConfigOption(
  config: SessionConfigOptions | null | undefined
): ConfigOption | null {
  return findConfigOptionByKeys(config, THINKING_CONFIG_KEYS);
}

export function matchConfigOptionValue(
  opt: ConfigOption | null | undefined,
  desired: string | undefined | null
): string | null {
  if (!opt || !Array.isArray(opt.options)) return null;
  const want = (desired ?? '').trim();
  if (!want) return null;
  const exact = opt.options.find((o) => o.value === want);
  if (exact) return exact.value;
  const wantLow = want.toLowerCase();
  const ci = opt.options.find((o) => o.value.trim().toLowerCase() === wantLow);
  return ci ? ci.value : null;
}

export function applyRecentConfigToTemplate(
  template: SessionConfigOptions | null | undefined,
  recent: RecentModelConfig | undefined
): SessionConfigOptions | null {
  if (!template) return null;
  const nextOptions = template.config_options.map((opt) => {
    const idLow = (opt.id || '').toLowerCase();
    const catLow = (opt.category || '').toLowerCase();
    if ((MODEL_CONFIG_KEYS as readonly string[]).some((k) => k === idLow || k === catLow)) {
      const matchedRecent = recent?.model ? matchConfigOptionValue(opt, recent.model) : null;
      if (matchedRecent) {
        return { ...opt, current_value: matchedRecent };
      }
      const matchedCurrent = matchConfigOptionValue(opt, opt.current_value);
      const fallbackValue = matchedCurrent ?? opt.options[0]?.value ?? '';
      return fallbackValue !== opt.current_value ? { ...opt, current_value: fallbackValue } : opt;
    }
    if ((THINKING_CONFIG_KEYS as readonly string[]).some((k) => k === idLow || k === catLow)) {
      const matchedRecent = recent?.thinking_level
        ? matchConfigOptionValue(opt, recent.thinking_level)
        : null;
      if (matchedRecent) {
        return { ...opt, current_value: matchedRecent };
      }
      const matchedCurrent = matchConfigOptionValue(opt, opt.current_value);
      const fallbackValue = matchedCurrent ?? opt.options[0]?.value ?? '';
      return fallbackValue !== opt.current_value ? { ...opt, current_value: fallbackValue } : opt;
    }
    return opt;
  });
  return {
    ...template,
    config_options: nextOptions,
  };
}

function isPlainRecord(val: unknown): val is Record<string, unknown> {
  return Boolean(val) && typeof val === 'object' && !Array.isArray(val);
}

export function normalizeConfigTemplate(raw: unknown): SessionConfigOptions | null {
  if (!isPlainRecord(raw)) return null;

  const rawConfigs = raw.config_options ?? raw.configOptions;
  if (rawConfigs !== undefined && rawConfigs !== null && !Array.isArray(rawConfigs)) {
    return null;
  }

  const config_options: ConfigOption[] = [];
  if (Array.isArray(rawConfigs)) {
    for (const entry of rawConfigs) {
      if (!isPlainRecord(entry)) continue;
      const rawId = entry.id ?? entry.config_id ?? entry.configId;
      const id = typeof rawId === 'string' ? rawId.trim() : '';
      if (!id) continue;
      const rawChoices = entry.options ?? entry.values ?? entry.choices;
      if (rawChoices !== undefined && rawChoices !== null && !Array.isArray(rawChoices)) {
        continue;
      }
      const options: ConfigOption['options'] = [];
      if (Array.isArray(rawChoices)) {
        for (const choice of rawChoices) {
          if (!isPlainRecord(choice)) continue;
          const rawVal = choice.value ?? choice.id;
          const value = typeof rawVal === 'string' ? rawVal.trim() : '';
          if (!value) continue;
          const rawLabel = choice.label ?? choice.name;
          const label = typeof rawLabel === 'string' && rawLabel.trim() ? rawLabel : value;
          const description = typeof choice.description === 'string' ? choice.description : '';
          options.push({ value, label, description });
        }
      }
      const rawName = entry.name ?? entry.label;
      const name = typeof rawName === 'string' && rawName.trim() ? rawName : id;
      const category = typeof entry.category === 'string' ? entry.category : '';
      const rawCurrent = entry.current_value ?? entry.currentValue ?? entry.value;
      const current_value = typeof rawCurrent === 'string' ? rawCurrent : '';
      config_options.push({ id, name, category, current_value, options });
    }
  }

  const rawCurrentMode = raw.current_mode_id ?? raw.currentModeId ?? raw.current_mode;
  if (
    rawCurrentMode !== undefined &&
    rawCurrentMode !== null &&
    typeof rawCurrentMode !== 'string'
  ) {
    return null;
  }
  let currentModeId: string | null =
    typeof rawCurrentMode === 'string' && rawCurrentMode.trim() ? rawCurrentMode.trim() : null;

  const modesRaw = raw.modes ?? raw.availableModes ?? raw.available_modes;
  let modesSource: unknown[] | null = null;
  if (modesRaw === undefined || modesRaw === null) {
    modesSource = [];
  } else if (Array.isArray(modesRaw)) {
    modesSource = modesRaw;
  } else if (isPlainRecord(modesRaw)) {
    const avail = modesRaw.availableModes ?? modesRaw.available_modes ?? modesRaw.modes;
    if (!Array.isArray(avail)) return null;
    modesSource = avail;
    if (!currentModeId) {
      const m = modesRaw.currentModeId ?? modesRaw.current_mode_id;
      if (typeof m === 'string' && m.trim()) currentModeId = m.trim();
    }
  } else {
    return null;
  }

  const modes: SessionConfigOptions['modes'] = [];
  for (const item of modesSource) {
    if (!isPlainRecord(item)) continue;
    const rawId = item.id ?? item.mode_id ?? item.modeId;
    const id = typeof rawId === 'string' ? rawId.trim() : '';
    if (!id) continue;
    const rawName = item.name ?? item.label;
    const name = typeof rawName === 'string' && rawName.trim() ? rawName : id;
    const description = typeof item.description === 'string' ? item.description : '';
    modes.push({ id, name, description });
  }

  const modeCfg = config_options.find(
    (c) => c.category.toLowerCase() === 'mode' || c.id.toLowerCase() === 'mode'
  );
  if (modes.length === 0 && modeCfg && modeCfg.options.length > 0) {
    for (const o of modeCfg.options) {
      modes.push({ id: o.value, name: o.label, description: o.description });
    }
  }
  if (!currentModeId && modeCfg?.current_value?.trim()) {
    currentModeId = modeCfg.current_value.trim();
  }
  if (
    currentModeId &&
    ['bypass', 'allow-all', 'auto_approve_all'].includes(currentModeId.toLowerCase())
  ) {
    currentModeId = null;
  }

  if (config_options.length === 0 && modes.length === 0) {
    return null;
  }

  return {
    config_options,
    modes,
    current_mode_id: currentModeId,
  };
}

function capConfigTemplateMap(
  map: Record<string, SessionConfigOptions>
): Record<string, SessionConfigOptions> {
  const entries = Object.entries(map);
  if (entries.length <= MAX_PERSISTED_CONFIG_TEMPLATES) return map;
  const trimmed: Record<string, SessionConfigOptions> = {};
  for (const [k, v] of entries.slice(-MAX_PERSISTED_CONFIG_TEMPLATES)) {
    trimmed[k] = v;
  }
  return trimmed;
}

function areConfigTemplatesEqual(
  a: SessionConfigOptions | undefined,
  b: SessionConfigOptions
): boolean {
  if (!a) return false;
  if (a === b) return true;
  return JSON.stringify(a) === JSON.stringify(b);
}

export function loadConfigTemplateByServer(): Record<string, SessionConfigOptions> {
  if (typeof window === 'undefined' || !window.localStorage) return {};
  try {
    const raw = window.localStorage.getItem(CONFIG_TEMPLATE_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!isPlainRecord(parsed)) return {};
    const validEntries: [string, SessionConfigOptions][] = [];
    for (const [k, v] of Object.entries(parsed)) {
      const serverId = k.trim();
      if (!serverId) continue;
      const normalized = normalizeConfigTemplate(v);
      if (normalized) {
        validEntries.push([serverId, normalized]);
      }
    }
    const out: Record<string, SessionConfigOptions> = {};
    for (const [k, v] of validEntries.slice(-MAX_PERSISTED_CONFIG_TEMPLATES)) {
      out[k] = v;
    }
    return out;
  } catch {
    return {};
  }
}

export function saveConfigTemplateByServer(map: Record<string, SessionConfigOptions>): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    const sanitized: Record<string, SessionConfigOptions> = {};
    for (const [k, v] of Object.entries(map)) {
      const serverId = k.trim();
      if (!serverId) continue;
      const normalized = normalizeConfigTemplate(v);
      if (normalized) {
        sanitized[serverId] = normalized;
      }
    }
    const capped = capConfigTemplateMap(sanitized);
    if (Object.keys(capped).length === 0) {
      window.localStorage.removeItem(CONFIG_TEMPLATE_STORAGE_KEY);
    } else {
      window.localStorage.setItem(CONFIG_TEMPLATE_STORAGE_KEY, JSON.stringify(capped));
    }
  } catch {
    // ignore storage quota / privacy errors
  }
}

export function normalizeCommandsTemplate(raw: unknown): SlashCommandItem[] | null {
  const normalized = normalizeSlashCommands(raw);
  return normalized.length > 0 ? normalized : null;
}

function capCommandsTemplateMap(
  map: Record<string, SlashCommandItem[]>
): Record<string, SlashCommandItem[]> {
  const entries = Object.entries(map);
  if (entries.length <= MAX_PERSISTED_COMMANDS_TEMPLATES) return map;
  const trimmed: Record<string, SlashCommandItem[]> = {};
  for (const [k, v] of entries.slice(-MAX_PERSISTED_COMMANDS_TEMPLATES)) {
    trimmed[k] = v;
  }
  return trimmed;
}

function areCommandsTemplatesEqual(
  a: SlashCommandItem[] | undefined,
  b: SlashCommandItem[]
): boolean {
  if (!a) return false;
  if (a === b) return true;
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (
      a[i].name !== b[i].name ||
      a[i].description !== b[i].description ||
      a[i].source !== b[i].source
    ) {
      return false;
    }
  }
  return true;
}

export function loadCommandsTemplateByServer(): Record<string, SlashCommandItem[]> {
  if (typeof window === 'undefined' || !window.localStorage) return {};
  try {
    const raw = window.localStorage.getItem(COMMANDS_TEMPLATE_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!isPlainRecord(parsed)) return {};
    const validEntries: [string, SlashCommandItem[]][] = [];
    for (const [k, v] of Object.entries(parsed)) {
      const serverId = k.trim();
      if (!serverId) continue;
      const normalized = normalizeCommandsTemplate(v);
      if (normalized) {
        validEntries.push([serverId, normalized]);
      }
    }
    const out: Record<string, SlashCommandItem[]> = {};
    for (const [k, v] of validEntries.slice(-MAX_PERSISTED_COMMANDS_TEMPLATES)) {
      out[k] = v;
    }
    return out;
  } catch {
    return {};
  }
}

export function saveCommandsTemplateByServer(map: Record<string, SlashCommandItem[]>): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    const sanitized: Record<string, SlashCommandItem[]> = {};
    for (const [k, v] of Object.entries(map)) {
      const serverId = k.trim();
      if (!serverId) continue;
      const normalized = normalizeCommandsTemplate(v);
      if (normalized) {
        sanitized[serverId] = normalized;
      }
    }
    const capped = capCommandsTemplateMap(sanitized);
    if (Object.keys(capped).length === 0) {
      window.localStorage.removeItem(COMMANDS_TEMPLATE_STORAGE_KEY);
    } else {
      window.localStorage.setItem(COMMANDS_TEMPLATE_STORAGE_KEY, JSON.stringify(capped));
    }
  } catch {
    // ignore storage quota / privacy errors
  }
}

export function loadLastModelConfigByServer(): Record<string, RecentModelConfig> {
  if (typeof window === 'undefined' || !window.localStorage) return {};
  try {
    const raw = window.localStorage.getItem(LAST_MODEL_CONFIG_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const out: Record<string, RecentModelConfig> = {};
    for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
      if (!k.trim() || !v || typeof v !== 'object' || Array.isArray(v)) continue;
      const obj = v as Record<string, unknown>;
      const model = typeof obj.model === 'string' ? obj.model.trim() : '';
      const thinkingLevel =
        typeof obj.thinking_level === 'string' ? obj.thinking_level.trim() : '';
      if (model || thinkingLevel) {
        out[k] = {
          ...(model ? { model } : {}),
          ...(thinkingLevel ? { thinking_level: thinkingLevel } : {}),
        };
      }
    }
    return out;
  } catch {
    return {};
  }
}

export function saveLastModelConfigByServer(map: Record<string, RecentModelConfig>): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    window.localStorage.setItem(LAST_MODEL_CONFIG_STORAGE_KEY, JSON.stringify(map));
  } catch {
    // ignore storage quota / privacy errors
  }
}

export function sessionKey(serverId: string, sessionId: string): string {
  return `${serverId}::${sessionId}`;
}

function parseSessionKey(key: string): [string, string] {
  const sep = key.indexOf('::');
  if (sep < 0) return [key, ''];
  return [key.slice(0, sep), key.slice(sep + 2)];
}

export function projectKey(serverId: string, projectId: string): string {
  return `${serverId}::${projectId}`;
}

export function gitBranchCacheKey(
  serverId: string,
  projectId: string,
  worktreePath?: string | null
): string {
  const base = projectKey(serverId, projectId);
  const norm = worktreePath ? normalizePathSlashes(worktreePath) : '';
  return norm ? `${base}::wt::${norm.toLowerCase()}` : base;
}

export const LAYOUT_STORAGE_KEY = 'tern:layout:v1';

export interface PersistedLayout {
  sidebarWidth: number;
  rightPaneWidth: number;
  terminalHeight: number;
  sidebarOpen: boolean;
  rightPaneOpen: boolean;
  rightPaneTab: RightPaneTab;
}

const DEFAULT_PERSISTED_LAYOUT: PersistedLayout = {
  sidebarWidth: 268,
  rightPaneWidth: 360,
  terminalHeight: 215,
  sidebarOpen: true,
  // Diff / Files / Swarm inspector starts closed on fresh launch; saved tern:layout:v1 overrides this.
  rightPaneOpen: false,
  rightPaneTab: 'diff',
};

const VALID_RIGHT_PANE_TABS = new Set<RightPaneTab>(['diff', 'files', 'swarm']);
const LAYOUT_PERSIST_DEBOUNCE_MS = 150;
let layoutPersistTimer: ReturnType<typeof setTimeout> | null = null;
let pendingLayoutSnapshot: PersistedLayout | null = null;

function clampLayoutNumber(raw: unknown, min: number, max: number, fallback: number): number {
  if (typeof raw !== 'number' || !Number.isFinite(raw)) return fallback;
  return Math.min(max, Math.max(min, Math.round(raw)));
}

export function loadPersistedLayout(): PersistedLayout {
  try {
    if (typeof localStorage === 'undefined') return { ...DEFAULT_PERSISTED_LAYOUT };
    const raw = localStorage.getItem(LAYOUT_STORAGE_KEY);
    if (!raw) return { ...DEFAULT_PERSISTED_LAYOUT };
    const parsed = JSON.parse(raw) as Record<string, unknown> | null;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { ...DEFAULT_PERSISTED_LAYOUT };
    }
    const tab = parsed.rightPaneTab;
    return {
      sidebarWidth: clampLayoutNumber(
        parsed.sidebarWidth,
        210,
        420,
        DEFAULT_PERSISTED_LAYOUT.sidebarWidth
      ),
      rightPaneWidth: clampLayoutNumber(
        parsed.rightPaneWidth,
        280,
        620,
        DEFAULT_PERSISTED_LAYOUT.rightPaneWidth
      ),
      terminalHeight: clampLayoutNumber(
        parsed.terminalHeight,
        140,
        480,
        DEFAULT_PERSISTED_LAYOUT.terminalHeight
      ),
      sidebarOpen:
        typeof parsed.sidebarOpen === 'boolean'
          ? parsed.sidebarOpen
          : DEFAULT_PERSISTED_LAYOUT.sidebarOpen,
      rightPaneOpen:
        typeof parsed.rightPaneOpen === 'boolean'
          ? parsed.rightPaneOpen
          : DEFAULT_PERSISTED_LAYOUT.rightPaneOpen,
      rightPaneTab:
        typeof tab === 'string' && VALID_RIGHT_PANE_TABS.has(tab as RightPaneTab)
          ? (tab as RightPaneTab)
          : DEFAULT_PERSISTED_LAYOUT.rightPaneTab,
    };
  } catch {
    return { ...DEFAULT_PERSISTED_LAYOUT };
  }
}

export function flushPersistedLayout(): void {
  if (layoutPersistTimer !== null) {
    clearTimeout(layoutPersistTimer);
    layoutPersistTimer = null;
  }
  if (!pendingLayoutSnapshot) return;
  const snapshot = pendingLayoutSnapshot;
  pendingLayoutSnapshot = null;
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(LAYOUT_STORAGE_KEY, JSON.stringify(snapshot));
    }
  } catch {
    // Ignore storage quota or private-mode errors.
  }
}

function schedulePersistLayout(
  state: Pick<
    AppState,
    | 'sidebarWidth'
    | 'sidebarCollapsed'
    | 'rightPaneOpen'
    | 'rightPaneWidth'
    | 'rightPaneTab'
    | 'terminalHeight'
  >
): void {
  pendingLayoutSnapshot = {
    sidebarWidth: state.sidebarWidth,
    rightPaneWidth: state.rightPaneWidth,
    terminalHeight: state.terminalHeight,
    sidebarOpen: !state.sidebarCollapsed,
    rightPaneOpen: state.rightPaneOpen,
    rightPaneTab: state.rightPaneTab,
  };
  if (layoutPersistTimer !== null) {
    clearTimeout(layoutPersistTimer);
  }
  layoutPersistTimer = setTimeout(flushPersistedLayout, LAYOUT_PERSIST_DEBOUNCE_MS);
}

if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('pagehide', flushPersistedLayout);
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
const draftPrewarmTimers = new Map<string, ReturnType<typeof setTimeout>>();
const prewarmUnsupportedServers = new Set<string>();
const fileIndexUnsupportedServers = new Set<string>();
const projectFileIndexCache = new Map<
  string,
  { files: IndexedFile[]; truncated: boolean; fetchedAt: number }
>();
const FILE_INDEX_CACHE_TTL_MS = 15_000;
const drainingQueueKeys = new Set<string>();
const promotingQueueKeys = new Set<string>();
const drainTimersByKey = new Map<string, ReturnType<typeof setTimeout>>();
const drainAttemptsByKey = new Map<string, number>();

function clearQueueDrainTimer(key?: string) {
  if (key) {
    const timer = drainTimersByKey.get(key);
    if (timer) {
      clearTimeout(timer);
      drainTimersByKey.delete(key);
    }
    return;
  }
  for (const timer of drainTimersByKey.values()) clearTimeout(timer);
  drainTimersByKey.clear();
}

function clearServerFileIndexCache(serverId: string) {
  const prefix = `${serverId}::`;
  for (const key of projectFileIndexCache.keys()) {
    if (key.startsWith(prefix)) projectFileIndexCache.delete(key);
  }
}

function extractSecurityWarning(
  payload: Record<string, unknown>,
  body: Record<string, unknown>
): string | null {
  for (const container of [body, payload]) {
    const meta = (container._meta ?? container.meta) as Record<string, unknown> | undefined;
    const raw = meta?.['agy.security.warning'];
    if (typeof raw === 'string' && raw.trim()) return raw.trim();
  }
  return null;
}

const MAX_CACHED_CHECKPOINTS_PER_SESSION = 60;
const VALID_CHECKPOINT_PHASES: ReadonlySet<string> = new Set([
  'pre',
  'post',
  'pre_restore',
  'restore',
]);

function parseCheckpointPayload(
  raw: Record<string, unknown>,
  fallbackTs = ''
): CheckpointInfo | null {
  const turnId = typeof raw.turn_id === 'string' ? raw.turn_id.trim() : '';
  if (!turnId) return null;
  const rawPhase = typeof raw.phase === 'string' ? raw.phase.trim() : '';
  return {
    turn_id: turnId,
    ref: typeof raw.ref === 'string' ? raw.ref : '',
    commit: typeof raw.commit === 'string' ? raw.commit : '',
    base_commit: typeof raw.base_commit === 'string' ? raw.base_commit : '',
    files_changed: Number(raw.files_changed ?? 0),
    additions: Number(raw.additions ?? 0),
    deletions: Number(raw.deletions ?? 0),
    created_at:
      typeof raw.created_at === 'string' && raw.created_at ? raw.created_at : fallbackTs,
    ...(VALID_CHECKPOINT_PHASES.has(rawPhase) ? { phase: rawPhase as CheckpointPhase } : {}),
  };
}

function upsertCheckpointList(
  list: readonly CheckpointInfo[],
  item: CheckpointInfo
): CheckpointInfo[] {
  const filtered = list.filter((entry) => entry.turn_id !== item.turn_id);
  return [item, ...filtered].slice(0, MAX_CACHED_CHECKPOINTS_PER_SESSION);
}

function resolveActiveWorktreePath(
  state: Pick<
    AppState,
    | 'activeServerId'
    | 'activeSessionId'
    | 'draftProjectId'
    | 'draftWorktreePath'
    | 'sessionsByServer'
    | 'projectsByServer'
  >,
  projectId: string | undefined
): string | undefined {
  if (!projectId) return undefined;
  const proj = (state.projectsByServer[state.activeServerId] ?? []).find(
    (p) => p.id === projectId
  );
  if (!state.activeSessionId) {
    const matchesDraftProject =
      !state.draftProjectId ||
      state.draftProjectId === PROJECT_FILTER_NONE ||
      state.draftProjectId === projectId;
    return resolveEffectiveWorktreePath({
      session: null,
      projectRoot: proj?.path,
      draftWorktreePath: matchesDraftProject ? state.draftWorktreePath : null,
    });
  }
  const sess = (state.sessionsByServer[state.activeServerId] ?? []).find(
    (s) => s.session_id === state.activeSessionId
  );
  if (!sess) return undefined;
  return resolveEffectiveWorktreePath({ session: sess, projectRoot: proj?.path });
}

function computeGitDirtyCount(status: GitStatusResponse): number {
  if (typeof status.dirty_count === 'number' && Number.isFinite(status.dirty_count)) {
    return Math.max(0, status.dirty_count);
  }
  const paths = new Set<string>();
  for (const entry of status.staged) paths.add(entry.path);
  for (const entry of status.unstaged) paths.add(entry.path);
  for (const entry of status.untracked) paths.add(entry.path);
  return paths.size;
}

function patchMainProjectGitSummary(
  projectsByServer: Record<string, ProjectSummary[]>,
  serverId: string,
  projectId: string,
  status: GitStatusResponse | undefined,
  worktreePath: string | undefined
): Record<string, ProjectSummary[]> {
  if (worktreePath || !status) return projectsByServer;
  const list = projectsByServer[serverId];
  if (!list) return projectsByServer;
  const idx = list.findIndex((p) => p.id === projectId);
  if (idx === -1) return projectsByServer;
  const current = list[idx];
  const nextBranch = status.branch?.trim() ? status.branch : current.git_branch;
  const nextDirty = computeGitDirtyCount(status);
  if (current.git_branch === nextBranch && current.dirty_count === nextDirty) {
    return projectsByServer;
  }
  const nextList = [...list];
  nextList[idx] = { ...current, git_branch: nextBranch, dirty_count: nextDirty };
  return { ...projectsByServer, [serverId]: nextList };
}

function omitServerCapability(
  map: Record<string, UnsupportedServerCapabilities>,
  serverId: string
): Record<string, UnsupportedServerCapabilities> {
  if (!(serverId in map)) return map;
  const next = { ...map };
  delete next[serverId];
  return next;
}

const sessionHistoryLoads = new Map<string, { liveAfterSeq: number }>();
const initialStreamSeqByServer = new Map<string, number>();
const snapshotSeqByServer = new Map<string, number>();
const lastAckedSeqByServer = new Map<string, number>();
const dbEpochByServer = new Map<string, string>();
const serverEpochGenerationByServer = new Map<string, object>();
const serverRefreshLoads = new Map<string, object>();
let dbEpochHydrated = false;
const wsPendingConnByServer = new Map<string, { baseUrl: string; token: string }>();
const wsConnectedByServer = new Map<string, { baseUrl: string; token: string }>();
const localTokenRefreshAttempted = new Set<string>();
const localTokenRefreshInFlight = new Set<string>();
const agyReadyPollTimers = new Map<string, ReturnType<typeof setTimeout>>();
const MARK_READ_DEBOUNCE_MS = 400;
const markReadTimers = new Map<string, ReturnType<typeof setTimeout>>();
const lastSentReadSeqBySession = new Map<string, number>();
const sessionReadUnsupportedServers = new Set<string>();
const readCursorGenerationByServer = new Map<string, object>();
const lastDraftSendSessionByServer = new Map<string, string | null>();
const legacySessionRefreshes = new Map<string, Promise<void>>();
const asyncReqSeq = {
  rightPane: 0,
  treePath: 0,
  openFile: 0,
  commitDiff: 0,
  quota: 0,
  ecosystem: 0,
};

function hydrateDbEpochs(): void {
  if (dbEpochHydrated) return;
  dbEpochHydrated = true;
  try {
    if (typeof localStorage === 'undefined') return;
    const raw = localStorage.getItem(DB_EPOCH_STORAGE_KEY);
    if (!raw) return;
    const parsed = JSON.parse(raw) as unknown;
    if (!isPlainRecord(parsed)) return;
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'string' && v.trim()) {
        dbEpochByServer.set(k, v.trim());
      }
    }
  } catch {
    // ignore storage errors
  }
}

function saveDbEpochs(): void {
  try {
    if (typeof localStorage === 'undefined') return;
    const out: Record<string, string> = {};
    for (const [k, v] of dbEpochByServer.entries()) {
      if (v) out[k] = v;
    }
    localStorage.setItem(DB_EPOCH_STORAGE_KEY, JSON.stringify(out));
  } catch {
    // ignore storage quota errors
  }
}

/** Non-reactive live WebSocket ack sequence cursor per server (avoids 33 Hz reactive servers[] churn). */
export function getServerLastAckedSeq(serverId: string): number {
  return lastAckedSeqByServer.get(serverId) ?? 0;
}

export function setServerLastAckedSeq(serverId: string, seq: number): void {
  if (!Number.isSafeInteger(seq) || seq <= 0) {
    lastAckedSeqByServer.set(serverId, 0);
    return;
  }
  lastAckedSeqByServer.set(serverId, seq);
}

export function resetServerLastAckedSeq(serverId?: string): void {
  if (serverId !== undefined) {
    lastAckedSeqByServer.delete(serverId);
    return;
  }
  lastAckedSeqByServer.clear();
}

export function getServerDbEpoch(serverId: string): string {
  hydrateDbEpochs();
  return dbEpochByServer.get(serverId) ?? '';
}

export function resetServerDbEpoch(serverId?: string, opts?: { persist?: boolean }): void {
  if (serverId !== undefined) {
    serverEpochGenerationByServer.delete(serverId);
    hydrateDbEpochs();
    dbEpochByServer.delete(serverId);
    if (opts?.persist !== false) saveDbEpochs();
    return;
  }
  dbEpochByServer.clear();
  serverEpochGenerationByServer.clear();
  dbEpochHydrated = false;
  if (opts?.persist) {
    try {
      if (typeof localStorage !== 'undefined') localStorage.removeItem(DB_EPOCH_STORAGE_KEY);
    } catch {
      // ignore
    }
  }
}

/** Returns the session created during the most recent draft send for `serverId`, if any. */
export function getLastDraftSendSessionId(serverId: string): string | null {
  return lastDraftSendSessionByServer.get(serverId) ?? null;
}

/** Clears debounced read-cursor timers and dedup cache (used on reset/logout/tests). */
export function resetReadCursorTracking(serverId?: string): void {
  if (serverId !== undefined) {
    readCursorGenerationByServer.delete(serverId);
    const prefix = `${serverId}::`;
    for (const [k, timer] of Array.from(markReadTimers.entries())) {
      if (k.startsWith(prefix)) {
        clearTimeout(timer);
        markReadTimers.delete(k);
      }
    }
    for (const k of Array.from(lastSentReadSeqBySession.keys())) {
      if (k.startsWith(prefix)) lastSentReadSeqBySession.delete(k);
    }
    sessionReadUnsupportedServers.delete(serverId);
    return;
  }
  for (const timer of markReadTimers.values()) clearTimeout(timer);
  markReadTimers.clear();
  lastSentReadSeqBySession.clear();
  sessionReadUnsupportedServers.clear();
  readCursorGenerationByServer.clear();
}

type SessionReadFields = Pick<
  SessionSummary,
  'last_read_seq' | 'latest_seq' | 'has_unread' | 'pending_permission_count' | 'attention_state'
>;

/** Merge read snapshots within one database epoch, regardless of response ordering. */
export function mergeSessionReadFields(cur: SessionSummary, fields: SessionReadFields): SessionSummary {
  const nextLastRead =
    fields.last_read_seq !== undefined || cur.last_read_seq !== undefined
      ? Math.max(cur.last_read_seq ?? 0, fields.last_read_seq ?? 0)
      : undefined;
  const nextLatest =
    fields.latest_seq !== undefined || cur.latest_seq !== undefined
      ? Math.max(cur.latest_seq ?? 0, fields.latest_seq ?? 0)
      : undefined;
  const nextHasUnread =
    nextLatest !== undefined
      ? nextLatest > (nextLastRead ?? 0)
      : fields.has_unread ?? cur.has_unread;
  const nextPermCount =
    fields.pending_permission_count !== undefined
      ? fields.pending_permission_count
      : cur.pending_permission_count;
  const attention = fields.attention_state ?? cur.attention_state;
  const nextAttention: AttentionState | undefined =
    (nextPermCount ?? 0) > 0 || cur.attention_state === 'permission_pending' || attention === 'permission_pending'
      ? 'permission_pending'
      : cur.status === 'error' || cur.attention_state === 'error' || attention === 'error'
        ? 'error'
        : cur.status === 'running' || cur.attention_state === 'running' || attention === 'running'
          ? 'running'
          : nextHasUnread === true
            ? 'unread_done'
            : nextHasUnread === false || attention === 'unread_done'
              ? 'idle'
              : attention;
  if (
    cur.last_read_seq === nextLastRead &&
    cur.latest_seq === nextLatest &&
    cur.has_unread === nextHasUnread &&
    cur.pending_permission_count === nextPermCount &&
    cur.attention_state === nextAttention
  ) {
    return cur;
  }
  return {
    ...cur,
    ...(nextLastRead !== undefined ? { last_read_seq: nextLastRead } : {}),
    ...(nextLatest !== undefined ? { latest_seq: nextLatest } : {}),
    ...(nextHasUnread !== undefined ? { has_unread: nextHasUnread } : {}),
    ...(nextPermCount !== undefined ? { pending_permission_count: nextPermCount } : {}),
    ...(nextAttention !== undefined ? { attention_state: nextAttention } : {}),
  };
}

function applySessionReadFields(
  list: SessionSummary[],
  sessionId: string,
  fields: SessionReadFields
): SessionSummary[] {
  const idx = list.findIndex((item) => item.session_id === sessionId);
  if (idx < 0) return list;
  const merged = mergeSessionReadFields(list[idx], fields);
  if (merged === list[idx]) return list;
  const next = [...list];
  next[idx] = merged;
  return next;
}

function clearServerModuleCaches(serverId: string): void {
  serverEpochGenerationByServer.delete(serverId);
  const prefix = `${serverId}::`;
  for (const k of Array.from(accumulators.keys())) {
    if (k.startsWith(prefix)) accumulators.delete(k);
  }
  for (const k of Array.from(optimisticBySession.keys())) {
    if (k.startsWith(prefix)) optimisticBySession.delete(k);
  }
  for (const k of Array.from(sessionHistoryLoads.keys())) {
    if (k.startsWith(prefix)) sessionHistoryLoads.delete(k);
  }
  resetReadCursorTracking(serverId);
}

function getServerEpochGeneration(serverId: string): object {
  const generation = serverEpochGenerationByServer.get(serverId) ?? {};
  serverEpochGenerationByServer.set(serverId, generation);
  return generation;
}

function reconcileServerEpochAndSeq(
  serverId: string,
  incomingEpoch: unknown,
  latestSeq: unknown
): boolean {
  hydrateDbEpochs();
  const cleanEpoch = typeof incomingEpoch === 'string' ? incomingEpoch.trim() : '';
  const prevEpoch = dbEpochByServer.get(serverId) ?? '';
  const epochChanged = Boolean(cleanEpoch && prevEpoch && cleanEpoch !== prevEpoch);
  const currentAck = getServerLastAckedSeq(serverId);
  const numLatest = typeof latestSeq === 'number' ? latestSeq : Number.NaN;
  // A REST snapshot may lag live WS events; matching epochs are authoritative.
  const seqRegressed =
    !(cleanEpoch && prevEpoch) &&
    Number.isSafeInteger(numLatest) && numLatest >= 0 && currentAck > 0 && numLatest < currentAck;

  if (cleanEpoch && cleanEpoch !== prevEpoch) {
    serverEpochGenerationByServer.delete(serverId);
    dbEpochByServer.set(serverId, cleanEpoch);
    saveDbEpochs();
  }

  if (epochChanged || seqRegressed) {
    lastAckedSeqByServer.set(serverId, 0);
    initialStreamSeqByServer.set(serverId, 0);
    snapshotSeqByServer.delete(serverId);
    wsConnectedByServer.delete(serverId);
    clearServerModuleCaches(serverId);
    return true;
  }
  return false;
}

function clearAgyReadyPoll(serverId?: string): void {
  if (serverId !== undefined) {
    const timer = agyReadyPollTimers.get(serverId);
    if (timer !== undefined) {
      clearTimeout(timer);
      agyReadyPollTimers.delete(serverId);
    }
    return;
  }
  for (const timer of agyReadyPollTimers.values()) clearTimeout(timer);
  agyReadyPollTimers.clear();
}

function revokeAttachmentUrls(items: readonly StagedAttachment[] | undefined): void {
  if (!items || items.length === 0) return;
  if (typeof URL === 'undefined' || typeof URL.revokeObjectURL !== 'function') return;
  for (const att of items) {
    if (att.previewUrl && att.previewUrl.startsWith('blob:')) {
      try {
        URL.revokeObjectURL(att.previewUrl);
      } catch {
        // ignore
      }
    }
  }
}

function getStagedListForKey(
  state: Pick<AppState, 'activeServerId' | 'activeSessionId' | 'stagedAttachments' | 'stagedAttachmentsBySession'>,
  threadKey: string
): StagedAttachment[] {
  if (threadKey in state.stagedAttachmentsBySession) {
    return state.stagedAttachmentsBySession[threadKey];
  }
  if (composerThreadKey(state.activeServerId, state.activeSessionId) === threadKey) {
    return state.stagedAttachments;
  }
  return [];
}

function withStagedListForKey(
  state: Pick<AppState, 'activeServerId' | 'activeSessionId' | 'stagedAttachments' | 'stagedAttachmentsBySession'>,
  threadKey: string,
  nextList: StagedAttachment[]
): Pick<AppState, 'stagedAttachments' | 'stagedAttachmentsBySession'> {
  const nextMap = { ...state.stagedAttachmentsBySession };
  if (nextList.length === 0) {
    delete nextMap[threadKey];
  } else {
    nextMap[threadKey] = nextList;
  }
  const activeKey = composerThreadKey(state.activeServerId, state.activeSessionId);
  return {
    stagedAttachmentsBySession: nextMap,
    stagedAttachments: activeKey === threadKey ? nextList : state.stagedAttachments,
  };
}

function getBtwForKey(
  state: Pick<AppState, 'activeServerId' | 'activeSessionId' | 'btwCard' | 'btwCardBySession'>,
  threadKey: string
): BtwCardState | null {
  if (threadKey in state.btwCardBySession) {
    return state.btwCardBySession[threadKey] ?? null;
  }
  const card = state.btwCard;
  if (!card) return null;
  const cardKey = composerThreadKey(card.serverId ?? state.activeServerId, card.sessionId || null);
  return cardKey === threadKey ? card : null;
}

function omitKeys<T>(record: Record<string, T>, keys: ReadonlySet<string>): Record<string, T> {
  let next: Record<string, T> | null = null;
  for (const key of keys) {
    if (key in record) {
      if (!next) next = { ...record };
      delete next[key];
    }
  }
  return next ?? record;
}

function omitServerKeyPrefix<T>(record: Record<string, T>, serverId: string): Record<string, T> {
  const prefix = `${serverId}::`;
  let next: Record<string, T> | null = null;
  for (const key of Object.keys(record)) {
    if (key.startsWith(prefix)) {
      if (!next) next = { ...record };
      delete next[key];
    }
  }
  return next ?? record;
}

function omitServerKey<T>(record: Record<string, T>, serverId: string): Record<string, T> {
  if (!(serverId in record)) return record;
  const next = { ...record };
  delete next[serverId];
  return next;
}

function pickDefaultVisibleSession(
  serverId: string,
  sessions: SessionSummary[],
  activityBySession: AppState['activityBySession'],
  childSessionRegistry: AppState['childSessionRegistry']
): SessionSummary | null {
  if (sessions.length === 0) return null;
  const childIds = collectChildSessionIds(
    serverId,
    sessions,
    activityBySession,
    childSessionRegistry
  );
  return sessions.find((s) => !s.archived && !childIds.has(s.session_id)) ?? null;
}

function buildPurgedSessionsPatch(
  state: AppState,
  keysToRemove: ReadonlySet<string>,
  base?: Partial<AppState>
): Partial<AppState> {
  const chatItemsBySession = omitKeys(base?.chatItemsBySession ?? state.chatItemsBySession, keysToRemove);
  const configBySession = omitKeys(base?.configBySession ?? state.configBySession, keysToRemove);
  const commandsBySession = omitKeys(base?.commandsBySession ?? state.commandsBySession, keysToRemove);
  const contextUsageBySession = omitKeys(base?.contextUsageBySession ?? state.contextUsageBySession, keysToRemove);
  const metricsBySession = omitKeys(base?.metricsBySession ?? state.metricsBySession, keysToRemove);
  const activityBySession = omitKeys(base?.activityBySession ?? state.activityBySession, keysToRemove);
  const queuedPromptsBySession = omitKeys(base?.queuedPromptsBySession ?? state.queuedPromptsBySession, keysToRemove);
  const prevLocalQueues = base?.localQueuedPromptsBySession ?? state.localQueuedPromptsBySession;
  const localQueuedPromptsBySession = omitKeys(prevLocalQueues, keysToRemove);
  if (localQueuedPromptsBySession !== prevLocalQueues) {
    savePersistedQueues(localQueuedPromptsBySession);
  }
  const parkedQueueBySession = omitKeys(base?.parkedQueueBySession ?? state.parkedQueueBySession, keysToRemove);
  const securityWarningBySession = omitKeys(base?.securityWarningBySession ?? state.securityWarningBySession, keysToRemove);
  const unreadBySession = omitKeys(base?.unreadBySession ?? state.unreadBySession, keysToRemove);
  const checkpointsBySession = omitKeys(base?.checkpointsBySession ?? state.checkpointsBySession, keysToRemove);
  const parkedBySession = omitKeys(base?.parkedBySession ?? state.parkedBySession, keysToRemove);
  const branchesBySession = omitKeys(base?.branchesBySession ?? state.branchesBySession, keysToRemove);
  const prevStagedMap = base?.stagedAttachmentsBySession ?? state.stagedAttachmentsBySession;
  for (const dk of keysToRemove) {
    revokeAttachmentUrls(prevStagedMap[dk]);
    accumulators.delete(dk);
    optimisticBySession.delete(dk);
    sessionHistoryLoads.delete(dk);
    const readTimer = markReadTimers.get(dk);
    if (readTimer !== undefined) {
      clearTimeout(readTimer);
      markReadTimers.delete(dk);
    }
    lastSentReadSeqBySession.delete(dk);
    clearQueueDrainTimer(dk);
    drainAttemptsByKey.delete(dk);
    clearComposerDraft(dk);
  }
  const stagedAttachmentsBySession = omitKeys(prevStagedMap, keysToRemove);
  const btwCardBySession = omitKeys(base?.btwCardBySession ?? state.btwCardBySession, keysToRemove);
  const activeKey = composerThreadKey(state.activeServerId, state.activeSessionId);
  if (keysToRemove.has(activeKey) && !(activeKey in prevStagedMap)) {
    revokeAttachmentUrls(state.stagedAttachments);
  }
  return {
    chatItemsBySession,
    configBySession,
    commandsBySession,
    contextUsageBySession,
    metricsBySession,
    activityBySession,
    queuedPromptsBySession,
    localQueuedPromptsBySession,
    parkedQueueBySession,
    securityWarningBySession,
    unreadBySession,
    checkpointsBySession,
    parkedBySession,
    branchesBySession,
    stagedAttachmentsBySession,
    btwCardBySession,
  };
}

function isTokenRotatedWsState(payload: tauri.BridgeWsStatePayload): boolean {
  if (payload.code === 4401) return true;
  if (payload.reason && /token rotated/i.test(payload.reason)) return true;
  if (payload.error && (/\b4401\b/.test(payload.error) || /token rotated/i.test(payload.error))) {
    return true;
  }
  return false;
}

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

function beginSessionHistoryLoad(key: string) {
  const load = { liveAfterSeq: accumulators.get(key)?.currentMaxSeq() ?? 0 };
  sessionHistoryLoads.set(key, load);
  return load;
}

function updateSessionValue<T>(record: Record<string, T>, key: string, value: T | null | undefined) {
  if (value === undefined) return record;
  const next = { ...record };
  if (value === null) delete next[key];
  else next[key] = value;
  return next;
}

function reconcileSessionRefresh(
  serverId: string,
  fetched: SessionSummary[],
  before: Pick<AppState, 'sessionsByServer' | 'metricsBySession'>,
  current: Pick<AppState, 'sessionsByServer' | 'metricsBySession'>
) {
  const oldIndex = before.sessionsByServer[serverId];
  const currentIndex = current.sessionsByServer[serverId];
  const changes = new Map<string, SessionSummary | null>();
  if (currentIndex !== oldIndex) {
    const oldById = new Map((oldIndex ?? []).map((session) => [session.session_id, session]));
    for (const session of currentIndex ?? []) {
      if (oldById.get(session.session_id) !== session) changes.set(session.session_id, session);
      oldById.delete(session.session_id);
    }
    for (const id of oldById.keys()) changes.set(id, null);
  }

  const metrics = { ...current.metricsBySession };
  const sessions = fetched.flatMap((session) => {
    const id = session.session_id;
    if (changes.has(id)) {
      const changed = changes.get(id);
      changes.delete(id);
      return changed ? [changed] : [];
    }
    const key = sessionKey(serverId, id);
    if (session.metrics && current.metricsBySession[key] === before.metricsBySession[key]) {
      metrics[key] = session.metrics;
    }
    return [session];
  });
  return { sessions: [...Array.from(changes.values()).filter((session) => session !== null), ...sessions], metrics };
}

async function getSessionHistory(target: BridgeTarget, sessionId: string): Promise<EventEnvelope[]> {
  const events: EventEnvelope[] = [];
  const pageSize = 500;
  let cursor = 0;
  while (true) {
    const { events: page } = await bridgeClient.getSessionEvents(target, sessionId, cursor, pageSize);
    events.push(...page);
    if (page.length < pageSize) return events;
    const next = page[page.length - 1].seq;
    if (next <= cursor) throw new Error('Session history cursor did not advance.');
    cursor = next;
  }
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
  soundCueEnabled: boolean;
  windowsProxy: WindowsProxyStatus | null;

  // Layout & navigation
  sidebarWidth: number;
  sidebarCollapsed: boolean;
  rightPaneOpen: boolean;
  rightPaneWidth: number;
  rightPaneTab: RightPaneTab;
  rightPaneFilesSubTab: RightPaneFilesSubTab;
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
  childInspector: ChildInspectorState | null;
  childSessionRegistry: ChildSessionRegistry;

  // Zero-session draft canvas state & persisted last conversation project / model config
  lastProjectByServer: Record<string, string>;
  lastModelConfigByServer: Record<string, RecentModelConfig>;
  configTemplateByServer: Record<string, SessionConfigOptions>;
  commandsTemplateByServer: Record<string, SlashCommandItem[]>;
  draftProjectId: string; // '__none__' | projectId
  draftProjectManuallySelected: boolean;
  draftModelManuallySelected: boolean;
  draftMode: string | null;
  draftAutoApproveAll: boolean;
  draftSandbox: boolean;
  draftWorktreePath: string | null;
  draftAdditionalDirs: string[];
  composerFocusNonce: number;
  composerDraftText: string;
  composerDraftNonce: number;
  pendingComposerInsert: PendingComposerInsert | null;

  // Active session & cached timelines
  chatItemsBySession: Record<string, ChatItem[]>;
  configBySession: Record<string, SessionConfigOptions>;
  commandsBySession: Record<string, SlashCommandItem[]>;
  contextUsageBySession: Record<string, ContextUsage>;
  metricsBySession: Record<string, SessionMetrics>;
  activityBySession: Record<string, AgentActivity>;
  queuedPromptsBySession: Record<string, QueuedPromptItem[]>;
  localQueuedPromptsBySession: Record<string, LocalQueuedPrompt[]>;
  parkedQueueBySession: Record<string, boolean>;
  securityWarningBySession: Record<string, string | null>;
  unreadBySession: Record<string, boolean>;
  checkpointsBySession: Record<string, CheckpointInfo[]>;
  worktreesByProject: Record<string, WorktreeInfo[]>;
  gitBranchesByProject: Record<string, GitBranchesResponse>;
  unsupportedCapabilitiesByServer: Record<string, UnsupportedServerCapabilities>;
  branchesBySession: Record<string, SessionSummary[]>;
  parkedBySession: Record<string, boolean>;
  btwCardBySession: Record<string, BtwCardState>;
  btwCard: BtwCardState | null;
  pendingPermissions: PendingPermission[];
  globalAutoApproveByServer: Record<string, boolean>;

  // Composer state (per-session staged attachments)
  stagedAttachmentsBySession: Record<string, StagedAttachment[]>;
  stagedAttachments: StagedAttachment[];
  pendingDraftMessage: PendingDraftMessage | null;
  isSendingPrompt: boolean;
  localPromptSend: { key: string; nonce: number } | null;

  // Right pane data (for active project)
  gitStatus: GitStatusResponse | null;
  diffFiles: GitDiffFile[];
  gitDiffTruncated: boolean;
  diffStaged: boolean;
  diffViewMode: 'unified' | 'split';
  selectedDiffPath: string | null;
  gitLog: GitLogEntry[];
  selectedCommitDiff: CommitDiffState | null;
  fileTreeByPath: Record<string, FileTreeEntry[]>;
  workspaceFileIndex: string[];
  currentTreePath: string;
  selectedFile: FileContentResponse | null;
  selectedFileHighlight: FileLineRange | null;
  selectedFileFocusNonce: number;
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
  setSoundCueEnabled: (enabled: boolean) => void;
  setSidebarWidth: (w: number) => void;
  setSidebarCollapsed: (collapsed: boolean) => void;
  setRightPaneOpen: (open: boolean) => void;
  setRightPaneWidth: (w: number) => void;
  setRightPaneTab: (tab: RightPaneTab) => void;
  setRightPaneFilesSubTab: (subTab: RightPaneFilesSubTab, opts?: { openPane?: boolean }) => void;
  setTerminalOpen: (open: boolean) => void;
  setTerminalHeight: (h: number) => void;
  setActiveModal: (modal: ModalKind) => void;
  setMissionControlOpen: (open: boolean) => void;
  setPreviewAttachment: (att: AppState['previewAttachment']) => void;
  pushToast: (toast: Omit<ToastNotice, 'id'>) => void;
  dismissToast: (id: string) => void;
  focusComposer: () => void;
  injectComposerDraft: (text: string) => void;
  insertComposerReference: (ref: string) => void;
  clearSessionUnread: (serverId: string, sessionId: string) => void;
  markSessionRead: (
    serverId: string,
    sessionId: string,
    opts?: { seq?: number; immediate?: boolean; force?: boolean }
  ) => Promise<void>;
  markAllSessionsRead: (serverId: string) => Promise<void>;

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
  scheduleDraftPrewarm: (
    serverId?: string,
    opts?: { projectId?: string | null; sandbox?: boolean }
  ) => void;
  cancelDraftPrewarm: (serverId?: string) => void;
  startNewDraft: (opts?: { projectId?: string; worktreePath?: string | null; focusComposer?: boolean }) => void;
  setDraftProjectId: (projectId: string) => void;
  setDraftModelConfig: (patch: RecentModelConfig) => void;
  setDraftMode: (mode: string | null, autoApproveAll?: boolean) => void;
  setDraftSandbox: (sandbox: boolean) => void;
  setDraftWorktreePath: (path: string | null) => void;
  addDraftAdditionalDir: (dirPath: string) => boolean;
  removeDraftAdditionalDir: (dirPath: string) => void;
  setSessionSearchQuery: (q: string) => void;
  selectSession: (serverId: string, sessionId: string, opts?: { asChildOf?: ParentSessionBreadcrumb; role?: string; title?: string }) => Promise<void>;
  openChildInspector: (
    serverId: string,
    parentSessionId: string,
    childSessionId: string,
    opts?: { title?: string; role?: string }
  ) => Promise<void>;
  refreshChildInspector: () => Promise<void>;
  closeChildInspector: () => void;
  returnToParentSession: () => Promise<void>;
  createSession: (opts: {
    projectId?: string;
    sandbox?: boolean;
    title?: string;
    additionalDirs?: string[];
    worktreePath?: string;
  }) => Promise<SessionSummary | null>;
  fetchSessionItemsForExport: (serverId: string, sessionId: string) => Promise<ChatItem[]>;
  renameSessionLocal: (serverId: string, sessionId: string, title: string) => void;
  patchSessionMeta: (
    serverId: string,
    sessionId: string,
    patch: PatchSessionMetaRequest
  ) => Promise<SessionSummary | null>;
  deleteSession: (serverId: string, sessionId: string) => Promise<void>;
  patchActiveSessionConfig: (patch: PatchSessionConfigRequest) => Promise<void>;

  // Prompt, attachments, permissions, Stage 2 (Rewind / Branch / BTW)
  stageFiles: (files: File[]) => Promise<void>;
  removeStagedAttachment: (localId: string) => void;
  sendPrompt: (text: string, mode?: PromptMode) => Promise<boolean>;
  cancelActiveTurn: (opts?: { clearQueue?: boolean; restoreToDraft?: boolean }) => Promise<void>;
  cancelQueuedPrompt: (queueId: string) => Promise<void>;
  sendQueuedPromptNow: (queueId: string) => Promise<void>;
  enqueueLocalPrompt: (rawText: string) => LocalQueuedPrompt | null;
  updateLocalQueuedPrompt: (queueId: string, nextText: string) => boolean;
  reorderLocalQueuedPrompts: (fromIndex: number, toIndex: number) => void;
  removeLocalQueuedPrompt: (queueId: string) => void;
  clearQueuedPrompts: () => Promise<void>;
  setQueueParked: (sessionKeyStr: string, parked: boolean) => void;
  resumeQueuedPrompts: () => Promise<void>;
  promoteQueuedRun: (queueId: string) => Promise<void>;
  editQueuedPrompt: (queueId: string, currentDraft?: string) => Promise<void>;
  dismissSessionSecurityWarning: (serverId: string, sessionId: string) => void;
  rewindSession: (targetSeq: number, editText?: string) => Promise<boolean>;
  forkSession: (opts?: {
    upToSeq?: number;
    title?: string;
    branchLabel?: string;
    initialPrompt?: string;
  }) => Promise<SessionSummary | null>;
  refreshSessionBranches: (serverId?: string, sessionId?: string) => Promise<void>;
  reloadSessionEvents: (serverId: string, sessionId: string) => Promise<void>;
  askBtw: (
    question: string,
    targetOverride?: { serverId: string; sessionId: string | null }
  ) => Promise<boolean>;
  dismissBtwCard: (serverId?: string, sessionId?: string | null) => void;
  retryBtwCard: () => Promise<boolean>;
  sendBtwToMain: () => Promise<void>;
  respondPermission: (perm: PendingPermission, optionId: string) => Promise<void>;
  allowAllInSession: (serverId: string, sessionId: string) => Promise<void>;
  refreshSystemPermissions: (serverId?: string) => Promise<void>;
  setGlobalAutoApproveAll: (enabled: boolean) => Promise<void>;

  // Right pane actions
  refreshRightPane: (opts?: { refreshFiles?: boolean }) => Promise<void>;
  openFileInDiff: (path: string, staged: boolean) => Promise<void>;
  setDiffStaged: (staged: boolean) => Promise<void>;
  setDiffViewMode: (mode: 'unified' | 'split') => void;
  selectDiffPath: (path: string) => void;
  loadTreePath: (path: string) => Promise<void>;
  openProjectFile: (
    path: string,
    opts?: { projectId?: string; lineRange?: FileLineRange | null; focusPreview?: boolean }
  ) => Promise<void>;
  openFileLink: (rawHref: string) => Promise<boolean>;
  searchWorkspaceFiles: (
    query: string,
    opts?: { signal?: AbortSignal; limit?: number; refresh?: boolean }
  ) => Promise<ProjectFilesResponse | null>;
  searchSessions: (
    serverId: string,
    query: string,
    opts?: { limit?: number; includeArchived?: boolean; signal?: AbortSignal }
  ) => Promise<SessionSearchResponse>;
  ensureWorkspaceFileIndex: (opts?: { refresh?: boolean }) => Promise<void>;

  // Wave 2: Commit inspection, worktrees, checkpoints & guarded git writes
  loadCommitDiff: (hash: string, projectId?: string) => Promise<GitShowResponse | null>;
  clearCommitDiff: () => void;
  loadWorktrees: (projectId?: string, serverId?: string) => Promise<WorktreeInfo[]>;
  createWorktree: (projectId: string, req: CreateWorktreeRequest) => Promise<WorktreeInfo | null>;
  deleteWorktree: (
    projectId: string,
    opts: { path: string; force?: boolean; deleteBranch?: boolean }
  ) => Promise<boolean>;
  loadCheckpoints: (serverId?: string, sessionId?: string) => Promise<CheckpointInfo[]>;
  getCheckpointDiff: (
    turnId: string,
    opts?: { serverId?: string; sessionId?: string; path?: string }
  ) => Promise<CheckpointDiffResponse | null>;
  restoreCheckpoint: (
    turnId: string,
    opts?: { serverId?: string; sessionId?: string }
  ) => Promise<CheckpointRestoreResponse | null>;
  loadGitBranches: (
    projectId?: string,
    opts?: { worktreePath?: string }
  ) => Promise<GitBranchesResponse | null>;
  gitCheckout: (req: GitCheckoutRequest, projectId?: string) => Promise<boolean>;
  gitStage: (req: GitStageRequest, projectId?: string) => Promise<boolean>;
  gitUnstage: (req: GitStageRequest, projectId?: string) => Promise<boolean>;
  gitDiscard: (req: GitDiscardRequest, projectId?: string) => Promise<boolean>;
  gitCommit: (req: GitCommitRequest, projectId?: string) => Promise<boolean>;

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
  gitDiffTruncated: false,
  selectedDiffPath: null as string | null,
  gitLog: [] as GitLogEntry[],
  selectedCommitDiff: null as CommitDiffState | null,
  fileTreeByPath: {} as Record<string, FileTreeEntry[]>,
  workspaceFileIndex: [] as string[],
  currentTreePath: '',
  selectedFile: null as FileContentResponse | null,
  selectedFileHighlight: null as FileLineRange | null,
};

function syncTrayFromState(state: Pick<AppState, 'sessionsByServer' | 'pendingPermissions'>) {
  let running = 0;
  for (const list of Object.values(state.sessionsByServer)) {
    for (const s of list) {
      if (
        !s.parked_waiting_subagents &&
        (s.status === 'running' || s.status === 'waiting_permission')
      ) {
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
  const clearDraftPrewarmTimer = (serverId?: string) => {
    if (serverId !== undefined) {
      const existing = draftPrewarmTimers.get(serverId);
      if (existing !== undefined) {
        clearTimeout(existing);
        draftPrewarmTimers.delete(serverId);
      }
      return;
    }
    for (const timer of draftPrewarmTimers.values()) {
      clearTimeout(timer);
    }
    draftPrewarmTimers.clear();
  };

  const isSessionCurrentlyIdle = (serverId: string, sessionId: string): boolean => {
    const state = get();
    const key = sessionKey(serverId, sessionId);
    const sess = (state.sessionsByServer[serverId] ?? []).find((s) => s.session_id === sessionId);
    return sess
      ? sess.status === 'idle' || sess.status === 'error' || Boolean(sess.parked_waiting_subagents)
      : Boolean(state.parkedBySession[key]);
  };

  const upsertOptimisticMessage = (
    serverId: string,
    sessionId: string,
    optMsg: OptimisticUserMessage,
    clearPendingDraftId?: string
  ) => {
    const key = sessionKey(serverId, sessionId);
    const acc = getOrCreateAccumulator(key, get().configBySession[key] ?? null);
    const prev = optimisticBySession.get(key) ?? [];
    const idx = prev.findIndex((o) => o.localId === optMsg.localId);
    const nextOpts = idx === -1 ? [...prev, optMsg] : prev.map((o, i) => (i === idx ? optMsg : o));
    const remaining = nextOpts.filter((o) => !acc.isConfirmedByServer(o));
    if (remaining.length > 0) {
      optimisticBySession.set(key, remaining);
    } else {
      optimisticBySession.delete(key);
    }
    const snapItems = acc.snapshot(remaining, false).items;
    set((s) => ({
      ...(clearPendingDraftId && s.pendingDraftMessage?.localId === clearPendingDraftId
        ? { pendingDraftMessage: null }
        : {}),
      chatItemsBySession: {
        ...s.chatItemsBySession,
        [key]: snapItems,
      },
    }));
  };

  const removeOptimisticMessage = (
    serverId: string,
    sessionId: string | null,
    localId: string,
    clearPendingDraftId?: string
  ) => {
    if (!sessionId) {
      if (clearPendingDraftId) {
        set((s) =>
          s.pendingDraftMessage?.localId === clearPendingDraftId
            ? { pendingDraftMessage: null }
            : {}
        );
      }
      return;
    }
    const key = sessionKey(serverId, sessionId);
    const prev = optimisticBySession.get(key);
    if (!prev || !prev.some((o) => o.localId === localId)) {
      if (clearPendingDraftId) {
        set((s) =>
          s.pendingDraftMessage?.localId === clearPendingDraftId
            ? { pendingDraftMessage: null }
            : {}
        );
      }
      return;
    }
    const remaining = prev.filter((o) => o.localId !== localId);
    if (remaining.length > 0) {
      optimisticBySession.set(key, remaining);
    } else {
      optimisticBySession.delete(key);
    }
    const acc = accumulators.get(key);
    const sessionExists = (get().sessionsByServer[serverId] ?? []).some(
      (s) => s.session_id === sessionId
    );
    const isIdle = isSessionCurrentlyIdle(serverId, sessionId);
    set((s) => ({
      ...(clearPendingDraftId && s.pendingDraftMessage?.localId === clearPendingDraftId
        ? { pendingDraftMessage: null }
        : {}),
      ...(acc && (sessionExists || key in s.chatItemsBySession)
        ? {
            chatItemsBySession: {
              ...s.chatItemsBySession,
              [key]: acc.snapshot(remaining, isIdle).items,
            },
          }
        : {}),
    }));
  };

  const createSessionInternal = async (
    {
      projectId,
      sandbox,
      title,
      additionalDirs,
      worktreePath,
    }: {
      projectId?: string;
      sandbox?: boolean;
      title?: string;
      additionalDirs?: string[];
      worktreePath?: string;
    },
    initialOptimistic?: { optMsg: OptimisticUserMessage; pendingDraftLocalId: string },
    migrateAttachmentIds?: ReadonlySet<string>
  ): Promise<SessionSummary | null> => {
    const serverId = get().activeServerId;
    clearDraftPrewarmTimer(serverId);
    const resolvedWorktreePath = (worktreePath ?? get().draftWorktreePath ?? '').trim() || undefined;
    if (
      additionalDirs?.some(isForbiddenGeminiPath) ||
      (resolvedWorktreePath && isForbiddenGeminiPath(resolvedWorktreePath))
    ) {
      get().pushToast({
        kind: 'error',
        title: '已拦截 .gemini 路径',
        detail: '工作区路径不能包含 .gemini 目录。',
      });
      return null;
    }

    const normalizedProjectId = normalizeProjectTarget(projectId);
    const recentModelConfig = get().lastModelConfigByServer[serverId];
    const requestedDraftMode = get().draftMode;
    const requestedDraftAutoApprove = get().draftAutoApproveAll;

    if (get().demoMode) {
      const demo = await loadDemoFixtures();
      const sid = `sess_${Date.now().toString(36)}`;
      const proj = normalizedProjectId
        ? (get().projectsByServer[serverId] ?? []).find((p) => p.id === normalizedProjectId)
        : undefined;
      const now = new Date().toISOString();
      const baseTemplate = get().configTemplateByServer[serverId] ?? demo.DEMO_CONFIG_OPTIONS;
      const baseDemoConfig =
        applyRecentConfigToTemplate(baseTemplate, recentModelConfig) ?? baseTemplate;
      const resolvedModeId = requestedDraftAutoApprove
        ? 'bypass'
        : requestedDraftMode || baseDemoConfig.current_mode_id || 'default';
      const resolvedDemoConfig: SessionConfigOptions = {
        ...baseDemoConfig,
        current_mode_id: resolvedModeId,
        auto_approve_all: requestedDraftAutoApprove || resolvedModeId === 'bypass',
      };
      const resolvedModel = findModelConfigOption(resolvedDemoConfig)?.current_value ?? '';
      const resolvedThinking = findThinkingConfigOption(resolvedDemoConfig)?.current_value ?? '';
      const newSess: SessionSummary = {
        session_id: sid,
        project_id: proj?.id ?? '',
        cwd: resolvedWorktreePath ?? proj?.path ?? 'C:\\Users\\dev\\AppData\\Local\\agy-bridge\\workspace',
        ...(resolvedWorktreePath ? { worktree_path: resolvedWorktreePath } : {}),
        pool: sandbox ? 'sandbox' : 'standard',
        title: title?.trim() || 'New Thread',
        status: 'idle',
        model: resolvedModel,
        thinking_level: resolvedThinking,
        mode: resolvedModeId,
        auto_approve_all: resolvedDemoConfig.auto_approve_all,
        subagent_count: 0,
        running_subagent_count: 0,
        has_swarm: false,
        swarm_working_count: 0,
        swarm_member_count: 0,
        created_at: now,
        updated_at: now,
      };
      const key = sessionKey(serverId, sid);
      const draftThreadKey = composerThreadKey(serverId, null);
      const nextThreadKey = composerThreadKey(serverId, sid);
      const nextLast = persistLastProject(serverId, newSess.project_id);
      set((s) => {
        const shouldActivate =
          s.activeServerId === serverId && (!initialOptimistic || s.activeSessionId === null);
        const nextStagedMap = { ...s.stagedAttachmentsBySession };
        if (migrateAttachmentIds && migrateAttachmentIds.size > 0) {
          const draftList = getStagedListForKey(s, draftThreadKey);
          const moved = draftList.filter((a) => migrateAttachmentIds.has(a.localId));
          const kept = draftList.filter((a) => !migrateAttachmentIds.has(a.localId));
          if (kept.length === 0) delete nextStagedMap[draftThreadKey];
          else nextStagedMap[draftThreadKey] = kept;
          if (moved.length > 0) {
            nextStagedMap[nextThreadKey] = [...(nextStagedMap[nextThreadKey] ?? []), ...moved];
          }
        }
        const effectiveActiveKey = shouldActivate
          ? nextThreadKey
          : composerThreadKey(s.activeServerId, s.activeSessionId);
        return {
          lastProjectByServer: nextLast,
          draftProjectId: toDraftProjectValue(newSess.project_id),
          draftProjectManuallySelected: false,
          draftModelManuallySelected: false,
          draftMode: null,
          draftAutoApproveAll: false,
          draftSandbox: false,
          draftWorktreePath: null,
          draftAdditionalDirs: [],
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], newSess),
          },
          ...(shouldActivate
            ? {
                activeSessionId: sid,
                btwCard: s.btwCardBySession[nextThreadKey] ?? null,
              }
            : {}),
          stagedAttachmentsBySession: nextStagedMap,
          stagedAttachments: nextStagedMap[effectiveActiveKey] ?? (shouldActivate ? [] : s.stagedAttachments),
          parentBreadcrumb: null,
          activeModal: null,
          chatItemsBySession: { ...s.chatItemsBySession, [key]: s.chatItemsBySession[key] ?? [] },
          configBySession: { ...s.configBySession, [key]: resolvedDemoConfig },
          configTemplateByServer: { ...s.configTemplateByServer, [serverId]: resolvedDemoConfig },
          commandsTemplateByServer: { ...s.commandsTemplateByServer, [serverId]: demo.DEMO_SLASH_COMMANDS },
          commandsBySession: { ...s.commandsBySession, [key]: demo.DEMO_SLASH_COMMANDS },
        };
      });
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
        ...(resolvedWorktreePath ? { worktree_path: resolvedWorktreePath } : {}),
        model: recentModelConfig?.model,
        thinking_level: recentModelConfig?.thinking_level,
      });

      let finalSession = res.session;
      let finalConfig = res.config;
      let finalCommands = res.available_commands;

      // Compatibility fallback for older remote agy-bridge instances that do not auto-apply
      // recent model/thinking defaults on POST /api/v1/sessions: apply model first (only if
      // valid in returned config_options and different from current_value), inspect refreshed
      // config_options, then apply thinking intensity if valid and different.
      if (recentModelConfig?.model) {
        const modelOpt = findModelConfigOption(finalConfig);
        const matchedModel = matchConfigOptionValue(modelOpt, recentModelConfig.model);
        if (matchedModel && modelOpt && matchedModel !== modelOpt.current_value) {
          try {
            const patched = await bridgeClient.patchSessionConfig(target, res.session_id, {
              model: matchedModel,
            });
            finalConfig = patched.config;
            if (patched.session) finalSession = patched.session;
            if (patched.available_commands.length > 0) {
              finalCommands = patched.available_commands;
            }
          } catch {
            // Keep bridge/ACP default cleanly; never fail session creation
          }
        }
      }

      if (recentModelConfig?.thinking_level) {
        const thinkingOpt = findThinkingConfigOption(finalConfig);
        const matchedThinking = matchConfigOptionValue(
          thinkingOpt,
          recentModelConfig.thinking_level
        );
        if (matchedThinking && thinkingOpt && matchedThinking !== thinkingOpt.current_value) {
          try {
            const patched = await bridgeClient.patchSessionConfig(target, res.session_id, {
              thinking_level: matchedThinking,
            });
            finalConfig = patched.config;
            if (patched.session) finalSession = patched.session;
            if (patched.available_commands.length > 0) {
              finalCommands = patched.available_commands;
            }
          } catch {
            // Keep bridge/ACP default cleanly; never fail session creation
          }
        }
      }

      if (requestedDraftMode || requestedDraftAutoApprove) {
        const modePatch: PatchSessionConfigRequest = {
          ...(requestedDraftMode ? { mode: requestedDraftMode } : {}),
          ...(requestedDraftAutoApprove ? { auto_approve_all: true } : {}),
        };
        try {
          const patched = await bridgeClient.patchSessionConfig(target, res.session_id, modePatch);
          finalConfig = patched.config;
          if (patched.session) finalSession = patched.session;
          if (patched.available_commands.length > 0) {
            finalCommands = patched.available_commands;
          }
        } catch (err) {
          get().pushToast({
            kind: 'warning',
            title: '未能应用草稿执行模式',
            detail: (err as Error).message,
          });
        }
      }

      const key = sessionKey(serverId, res.session_id);
      const nextLast = persistLastProject(serverId, finalSession?.project_id ?? normalizedProjectId);

      let promotedChatItems: ChatItem[] | undefined;
      if (initialOptimistic) {
        const acc = getOrCreateAccumulator(key, finalConfig);
        const prevOpts = optimisticBySession.get(key) ?? [];
        const nextOpts = prevOpts.some((o) => o.localId === initialOptimistic.optMsg.localId)
          ? prevOpts
          : [...prevOpts, initialOptimistic.optMsg];
        const remaining = nextOpts.filter((o) => !acc.isConfirmedByServer(o));
        if (remaining.length > 0) {
          optimisticBySession.set(key, remaining);
        } else {
          optimisticBySession.delete(key);
        }
        promotedChatItems = acc.snapshot(remaining, false).items;
      }

      const accLatestCommands = accumulators.get(key)?.latestCommands;
      const draftThreadKey = composerThreadKey(serverId, null);
      const nextThreadKey = composerThreadKey(serverId, res.session_id);
      set((s) => {
        const shouldActivate =
          s.activeServerId === serverId && (!initialOptimistic || s.activeSessionId === null);
        const nextStagedMap = { ...s.stagedAttachmentsBySession };
        if (migrateAttachmentIds && migrateAttachmentIds.size > 0) {
          const draftList = getStagedListForKey(s, draftThreadKey);
          const moved = draftList.filter((a) => migrateAttachmentIds.has(a.localId));
          const kept = draftList.filter((a) => !migrateAttachmentIds.has(a.localId));
          if (kept.length === 0) delete nextStagedMap[draftThreadKey];
          else nextStagedMap[draftThreadKey] = kept;
          if (moved.length > 0) {
            nextStagedMap[nextThreadKey] = [...(nextStagedMap[nextThreadKey] ?? []), ...moved];
          }
        }
        const effectiveActiveKey = shouldActivate
          ? nextThreadKey
          : composerThreadKey(s.activeServerId, s.activeSessionId);
        const existingSessionCommands = s.commandsBySession[key];
        const resolvedCommands =
          finalCommands.length > 0
            ? finalCommands
            : accLatestCommands && accLatestCommands.length > 0
              ? accLatestCommands
              : existingSessionCommands && existingSessionCommands.length > 0
                ? existingSessionCommands
                : [];
        const nextTemplates = persistConfigTemplate(serverId, finalConfig, s.configTemplateByServer);
        const nextCommandsTemplates = persistCommandsTemplate(
          serverId,
          resolvedCommands,
          s.commandsTemplateByServer
        );
        return {
          lastProjectByServer: nextLast,
          draftProjectId: toDraftProjectValue(finalSession?.project_id ?? normalizedProjectId),
          draftProjectManuallySelected: false,
          draftModelManuallySelected: false,
          draftMode: null,
          draftAutoApproveAll: false,
          draftSandbox: false,
          draftWorktreePath: null,
          draftAdditionalDirs: [],
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], finalSession),
          },
          ...(shouldActivate
            ? {
                activeSessionId: res.session_id,
                parentBreadcrumb: null,
                btwCard: s.btwCardBySession[nextThreadKey] ?? null,
              }
            : {}),
          stagedAttachmentsBySession: nextStagedMap,
          stagedAttachments: nextStagedMap[effectiveActiveKey] ?? (shouldActivate ? [] : s.stagedAttachments),
          ...(initialOptimistic &&
          s.pendingDraftMessage?.localId === initialOptimistic.pendingDraftLocalId
            ? { pendingDraftMessage: null }
            : {}),
          activeModal: null,
          chatItemsBySession: {
            ...s.chatItemsBySession,
            [key]: promotedChatItems ?? s.chatItemsBySession[key] ?? [],
          },
          configBySession: { ...s.configBySession, [key]: finalConfig },
          ...(nextTemplates !== s.configTemplateByServer
            ? { configTemplateByServer: nextTemplates }
            : {}),
          ...(nextCommandsTemplates !== s.commandsTemplateByServer
            ? { commandsTemplateByServer: nextCommandsTemplates }
            : {}),
          commandsBySession: { ...s.commandsBySession, [key]: resolvedCommands },
        };
      });
      if (get().rightPaneOpen) void get().refreshRightPane();
      return finalSession;
    } catch (err) {
      const starting = isAgyStartingError(err);
      get().pushToast({
        kind: starting ? 'info' : 'error',
        title: starting ? '正在连接 agy 运行时…' : '创建对话失败',
        detail: formatBridgeErrorMessage(err),
      });
      return null;
    }
  };

  const persistLastProject = (serverId: string, projectId: string | undefined | null) => {
    const nextVal = toDraftProjectValue(projectId);
    const prev = get().lastProjectByServer;
    if (prev[serverId] === nextVal) return prev;
    const next = { ...prev, [serverId]: nextVal };
    saveLastProjectByServer(next);
    return next;
  };

  const persistLastModelConfig = (
    serverId: string,
    patch: RecentModelConfig,
    baseMap?: Record<string, RecentModelConfig>
  ) => {
    const model = patch.model?.trim() || '';
    const thinkingLevel = patch.thinking_level?.trim() || '';
    const prevMap = baseMap ?? get().lastModelConfigByServer;
    if (!model && !thinkingLevel) return prevMap;
    const prevEntry = prevMap[serverId] ?? {};
    const nextModel = model || prevEntry.model;
    const nextThinking = thinkingLevel || prevEntry.thinking_level;
    if (nextModel === prevEntry.model && nextThinking === prevEntry.thinking_level) {
      return prevMap;
    }
    const nextEntry: RecentModelConfig = {
      ...(nextModel ? { model: nextModel } : {}),
      ...(nextThinking ? { thinking_level: nextThinking } : {}),
    };
    const nextMap = { ...prevMap, [serverId]: nextEntry };
    saveLastModelConfigByServer(nextMap);
    return nextMap;
  };

  const persistConfigTemplate = (
    serverId: string,
    rawTemplate: unknown,
    baseMap?: Record<string, SessionConfigOptions>
  ): Record<string, SessionConfigOptions> => {
    const prevMap = baseMap ?? get().configTemplateByServer;
    const cleanId = serverId.trim();
    if (!cleanId) return prevMap;
    const normalized = normalizeConfigTemplate(rawTemplate);
    if (!normalized) return prevMap;
    if (areConfigTemplatesEqual(prevMap[cleanId], normalized)) {
      return prevMap;
    }
    const nextMap: Record<string, SessionConfigOptions> = {};
    for (const [k, v] of Object.entries(prevMap)) {
      if (k !== cleanId) nextMap[k] = v;
    }
    nextMap[cleanId] = normalized;
    const capped = capConfigTemplateMap(nextMap);
    if (!get().demoMode) {
      saveConfigTemplateByServer(capped);
    }
    return capped;
  };

  const pruneConfigTemplate = (
    serverId: string,
    baseMap?: Record<string, SessionConfigOptions>
  ): Record<string, SessionConfigOptions> => {
    const prevMap = baseMap ?? get().configTemplateByServer;
    const cleanId = serverId.trim();
    if (!cleanId) return prevMap;
    const hasInMemory = cleanId in prevMap;
    let nextMap = prevMap;
    if (hasInMemory) {
      nextMap = { ...prevMap };
      delete nextMap[cleanId];
    }
    if (!get().demoMode) {
      if (hasInMemory) {
        saveConfigTemplateByServer(nextMap);
      } else {
        const persisted = loadConfigTemplateByServer();
        if (cleanId in persisted) {
          delete persisted[cleanId];
          saveConfigTemplateByServer(persisted);
        }
      }
    }
    return nextMap;
  };

  const persistCommandsTemplate = (
    serverId: string,
    rawCommands: unknown,
    baseMap?: Record<string, SlashCommandItem[]>
  ): Record<string, SlashCommandItem[]> => {
    const prevMap = baseMap ?? get().commandsTemplateByServer;
    const cleanId = serverId.trim();
    if (!cleanId) return prevMap;
    const normalized = normalizeCommandsTemplate(rawCommands);
    if (!normalized) return prevMap;
    if (areCommandsTemplatesEqual(prevMap[cleanId], normalized)) {
      return prevMap;
    }
    const nextMap: Record<string, SlashCommandItem[]> = {};
    for (const [k, v] of Object.entries(prevMap)) {
      if (k !== cleanId) nextMap[k] = v;
    }
    nextMap[cleanId] = normalized;
    const capped = capCommandsTemplateMap(nextMap);
    if (!get().demoMode) {
      saveCommandsTemplateByServer(capped);
    }
    return capped;
  };

  const pruneCommandsTemplate = (
    serverId: string,
    baseMap?: Record<string, SlashCommandItem[]>
  ): Record<string, SlashCommandItem[]> => {
    const prevMap = baseMap ?? get().commandsTemplateByServer;
    const cleanId = serverId.trim();
    if (!cleanId) return prevMap;
    const hasInMemory = cleanId in prevMap;
    let nextMap = prevMap;
    if (hasInMemory) {
      nextMap = { ...prevMap };
      delete nextMap[cleanId];
    }
    if (!get().demoMode) {
      if (hasInMemory) {
        saveCommandsTemplateByServer(nextMap);
      } else {
        const persisted = loadCommandsTemplateByServer();
        if (cleanId in persisted) {
          delete persisted[cleanId];
          saveCommandsTemplateByServer(persisted);
        }
      }
    }
    return nextMap;
  };

  const scheduleAgyReadyPoll = (serverId: string) => {
    if (get().demoMode || agyReadyPollTimers.has(serverId)) return;
    const timer = setTimeout(() => {
      agyReadyPollTimers.delete(serverId);
      const cur = get();
      if (cur.demoMode) return;
      const srv = cur.servers.find((s) => s.id === serverId);
      if (!srv || srv.connectionState !== 'connected' || srv.info?.agy_ready !== false) return;
      const target = getTarget(cur.servers, serverId);
      if (!target) return;
      void bridgeClient
        .getInfo(target)
        .then(({ info, latencyMs }) => {
          const latest = get();
          if (!latest.servers.some((s) => s.id === serverId)) return;
          set((s) => ({
            servers: s.servers.map((item) =>
              item.id === serverId ? { ...item, info, latencyMs } : item
            ),
          }));
          if (info.agy_ready) {
            clearAgyReadyPoll(serverId);
            void get().syncServerProjectsAndSessions(serverId, { forceSync: true });
          } else {
            scheduleAgyReadyPoll(serverId);
          }
        })
        .catch(() => {
          const latest = get();
          const still = latest.servers.find((s) => s.id === serverId);
          if (still && still.connectionState === 'connected' && still.info?.agy_ready === false) {
            scheduleAgyReadyPoll(serverId);
          }
        });
    }, AGY_READY_POLL_MS);
    agyReadyPollTimers.set(serverId, timer);
  };

  const connectServerWs = async (
    serverId: string,
    target: BridgeTarget,
    afterSeq: number | undefined,
    opts?: { force?: boolean }
  ) => {
    const existing = wsConnectedByServer.get(serverId);
    if (
      !opts?.force &&
      existing &&
      existing.baseUrl === target.baseUrl &&
      existing.token === target.token
    ) {
      return;
    }
    wsPendingConnByServer.set(serverId, { baseUrl: target.baseUrl, token: target.token });
    await tauri.bridgeWsConnect({
      server_id: serverId,
      ws_url: buildWsUrl(target.baseUrl, afterSeq),
      token: target.token,
      bypass_proxy: true,
    });
  };

  const processWsBatch = (batch: { serverId: string; envelope: EventEnvelope }[]) => {
    const state = get();
    let servers = state.servers;
    let sessionsByServer = state.sessionsByServer;
    let metricsBySession = state.metricsBySession;
    let parkedBySession = state.parkedBySession;
    let pendingPermissions = state.pendingPermissions;
    let queuedPromptsBySession = state.queuedPromptsBySession;
    let parkedQueueBySession = state.parkedQueueBySession;
    let securityWarningBySession = state.securityWarningBySession;
    let unreadBySession = state.unreadBySession;
    let checkpointsBySession = state.checkpointsBySession;
    const touchedSessionKeys = new Set<string>();
    const rewoundSessionKeys = new Set<string>();
    const deletedSessionKeys = new Set<string>();
    const idleSessionsForQueueDrain = new Set<string>();
    const activeCompletedReadSeqs = new Map<string, number>();
    const newServerInfoPatches = new Map<string, Partial<ManagedServer>>();
    const serversReadyTransition = new Set<string>();
    const serversSyncTruncated = new Set<string>();
    const serversEpochReset = new Set<string>();
    const serversMissingProjects = new Set<string>();
    const serversMissingSessions = new Set<string>();
    let sessionsChanged = false;
    let metricsChanged = false;
    let parkedChanged = false;
    let permsChanged = false;
    let queueChanged = false;
    let parkedQueueChanged = false;
    let securityWarningChanged = false;
    let unreadChanged = false;
    let checkpointsChanged = false;

    const isBackgroundTarget = (srvId: string, sessionId: string): boolean => {
      if (typeof document !== 'undefined' && document.hidden) return true;
      return Boolean(sessionId) && (state.activeServerId !== srvId || state.activeSessionId !== sessionId);
    };

    const resolveSessionNoticeTitle = (srvId: string, sessionId: string): string => {
      const match = (sessionsByServer[srvId] ?? []).find((s) => s.session_id === sessionId);
      return match?.title?.trim() || 'Tern 对话';
    };

    const markUnreadIfBackground = (srvId: string, sessionId: string) => {
      if (!sessionId) return;
      if (state.activeServerId === srvId && state.activeSessionId === sessionId) return;
      const sk = sessionKey(srvId, sessionId);
      if (unreadBySession[sk]) return;
      if (unreadBySession === state.unreadBySession) {
        unreadBySession = { ...unreadBySession };
      }
      unreadBySession[sk] = true;
      unreadChanged = true;
    };

    const recordCheckpoint = (sk: string, raw: Record<string, unknown>, ts: string) => {
      const cp = parseCheckpointPayload(raw, ts);
      if (!cp) return;
      if (checkpointsBySession === state.checkpointsBySession) {
        checkpointsBySession = { ...checkpointsBySession };
      }
      checkpointsBySession[sk] = upsertCheckpointList(checkpointsBySession[sk] ?? [], cp);
      checkpointsChanged = true;
    };

    for (const { serverId, envelope } of batch) {
      if (envelope.seq > 0) {
        const srv = servers.find((s) => s.id === serverId);
        const ack = getServerLastAckedSeq(serverId);
        if (srv && envelope.seq > ack) {
          lastAckedSeqByServer.set(serverId, envelope.seq);
        }
      }

      const payload = (envelope.payload ?? {}) as Record<string, unknown>;

      if (envelope.type === 'sync.snapshot') {
        const latestSeq = Number(payload.latest_seq ?? 0);
        const safeLatest = Number.isSafeInteger(latestSeq) ? latestSeq : 0;
        if (reconcileServerEpochAndSeq(serverId, payload.db_epoch, safeLatest)) {
          serversEpochReset.add(serverId);
        }
        snapshotSeqByServer.set(serverId, safeLatest);
        const snapSessions = Array.isArray(payload.sessions_summary)
          ? (payload.sessions_summary as SessionSummary[])
          : null;
        if (snapSessions) {
          sessionsByServer = { ...sessionsByServer, [serverId]: snapSessions };
          sessionsChanged = true;
          for (const s of snapSessions) {
            const sk = sessionKey(serverId, s.session_id);
            if (s.metrics) {
              if (metricsBySession === state.metricsBySession) {
                metricsBySession = { ...metricsBySession };
              }
              metricsBySession[sk] = s.metrics;
              metricsChanged = true;
            }
            if (s.parked_waiting_subagents !== undefined) {
              if (parkedBySession === state.parkedBySession) {
                parkedBySession = { ...parkedBySession };
              }
              parkedBySession[sk] = Boolean(s.parked_waiting_subagents);
              parkedChanged = true;
            }
            if (
              (s.status === 'idle' || s.status === 'error' || s.parked_waiting_subagents) &&
              accumulators.has(sk)
            ) {
              touchedSessionKeys.add(sk);
            }
          }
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
        continue;
      }

      if (envelope.type === 'sync.truncated') {
        const latestSeq = Number(payload.latest_seq ?? 0);
        const srv = servers.find((s) => s.id === serverId);
        const epochReset = reconcileServerEpochAndSeq(
          serverId,
          payload.db_epoch,
          Number.isSafeInteger(latestSeq) ? latestSeq : undefined
        );
        if (epochReset) {
          serversEpochReset.add(serverId);
        } else {
          const ack = getServerLastAckedSeq(serverId);
          if (srv && Number.isSafeInteger(latestSeq) && latestSeq > ack) {
            lastAckedSeqByServer.set(serverId, latestSeq);
          }
        }
        serversSyncTruncated.add(serverId);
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
                latest_seq: getServerLastAckedSeq(serverId),
                active_task_count: 0,
                pending_permission_count: 0,
              };
          newServerInfoPatches.set(serverId, {
            ...(newServerInfoPatches.get(serverId) ?? {}),
            info: nextInfo,
          });
          if (nextReady) {
            clearAgyReadyPoll(serverId);
          } else if (payload.agy_ready === false) {
            scheduleAgyReadyPoll(serverId);
          }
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

      const sid = envelope.session_id;
      const key = sessionKey(serverId, sid);
      const coveredBySnapshot = envelope.seq > 0 && envelope.seq <= (snapshotSeqByServer.get(serverId) ?? 0);
      if (sid && deletedSessionKeys.has(key)) continue;

      if (envelope.type === 'permission.requested') {
        if (coveredBySnapshot) continue;
        const perm = normalizePermission(payload, serverId, envelope.session_id);
        if (!pendingPermissions.some((p) => p.req_id === perm.req_id)) {
          pendingPermissions = [...pendingPermissions, perm];
          permsChanged = true;
          void tauri.showNativeNotification({
            title: perm.risk_level === 'high' ? '需要高风险权限审批' : '收到权限审批请求',
            body: `${perm.title}: ${perm.command_or_path || perm.summary}`,
            tag: perm.req_id,
            urgency: perm.risk_level === 'high' ? 'high' : 'normal',
          });
          if (state.soundCueEnabled) {
            playCue('approval', { enabled: true });
          }
        }
        if (perm.session_id) {
          sessionsByServer = updateSessionStatusInMap(
            sessionsByServer,
            serverId,
            perm.session_id,
            'waiting_permission'
          );
          sessionsChanged = true;
          markUnreadIfBackground(serverId, perm.session_id);
        }
        continue;
      }

      if (envelope.type === 'permission.resolved') {
        if (coveredBySnapshot) continue;
        const reqId = String(payload.req_id ?? payload.reqId ?? '');
        if (reqId) {
          pendingPermissions = pendingPermissions.filter((p) => p.req_id !== reqId);
          permsChanged = true;
        }
        continue;
      }

      if (!sid) continue;

      if (envelope.type === 'session.created') {
        const session = payload.session as SessionSummary | undefined;
        const list = sessionsByServer[serverId] ?? [];
        if (!coveredBySnapshot && session?.session_id === sid && !list.some((item) => item.session_id === sid)) {
          sessionsByServer = { ...sessionsByServer, [serverId]: upsertSession(list, session) };
          sessionsChanged = true;
          if (session.metrics) {
            if (metricsBySession === state.metricsBySession) metricsBySession = { ...metricsBySession };
            metricsBySession[key] = session.metrics;
            metricsChanged = true;
          }
          if (session.project_id && !(state.projectsByServer[serverId] ?? []).some((p) => p.id === session.project_id)) {
            serversMissingProjects.add(serverId);
          }
        }
        continue;
      }

      if (envelope.type === 'session.updated') {
        const updated = payload.session as SessionSummary | undefined;
        if (updated?.session_id === sid) {
          const hasPendingPerm = pendingPermissions.some(
            (p) => p.server_id === serverId && p.session_id === sid
          );
          const guardedUpdated =
            hasPendingPerm && updated.status === 'running'
              ? { ...updated, status: 'waiting_permission' as const }
              : updated;
          const list = sessionsByServer[serverId] ?? [];
          const exists = list.some((item) => item.session_id === sid);
          sessionsByServer = {
            ...sessionsByServer,
            [serverId]: exists
              ? list.map((item) => (item.session_id === sid ? { ...item, ...guardedUpdated } : item))
              : upsertSession(list, guardedUpdated),
          };
          sessionsChanged = true;
        }
        continue;
      }

      if (envelope.type === 'session.read' || envelope.type === 'session.read_updated') {
        const targetSid = String(payload.session_id ?? sid);
        if (targetSid) {
          const targetKey = sessionKey(serverId, targetSid);
          const list = sessionsByServer[serverId] ?? [];
          const nextList = applySessionReadFields(list, targetSid, {
            last_read_seq: typeof payload.last_read_seq === 'number' ? payload.last_read_seq : undefined,
            latest_seq: typeof payload.latest_seq === 'number' ? payload.latest_seq : undefined,
            has_unread: typeof payload.has_unread === 'boolean' ? payload.has_unread : undefined,
            pending_permission_count:
              typeof payload.pending_permission_count === 'number' ? payload.pending_permission_count : undefined,
            attention_state:
              typeof payload.attention_state === 'string' ? (payload.attention_state as AttentionState) : undefined,
          });
          if (nextList !== list) {
            sessionsByServer = { ...sessionsByServer, [serverId]: nextList };
            sessionsChanged = true;
          }
          if (
            typeof payload.last_read_seq === 'number' &&
            payload.last_read_seq > (lastSentReadSeqBySession.get(targetKey) ?? -1)
          ) {
            lastSentReadSeqBySession.set(targetKey, payload.last_read_seq);
          }
          const mergedSession = nextList.find((item) => item.session_id === targetSid);
          if (mergedSession?.has_unread === false && unreadBySession[targetKey]) {
            if (unreadBySession === state.unreadBySession) {
              unreadBySession = { ...unreadBySession };
            }
            delete unreadBySession[targetKey];
            unreadChanged = true;
          }
        }
        continue;
      }

      if (envelope.type === 'session.deleted') {
        if (coveredBySnapshot && (sessionsByServer[serverId] ?? []).some((item) => item.session_id === sid)) continue;
        sessionsByServer = {
          ...sessionsByServer,
          [serverId]: (sessionsByServer[serverId] ?? []).filter((item) => item.session_id !== sid),
        };
        sessionsChanged = true;
        accumulators.delete(key);
        optimisticBySession.delete(key);
        sessionHistoryLoads.delete(key);
        touchedSessionKeys.delete(key);
        rewoundSessionKeys.delete(key);
        deletedSessionKeys.add(key);
        const remainingPermissions = pendingPermissions.filter((p) => !(p.server_id === serverId && p.session_id === sid));
        permsChanged ||= remainingPermissions.length !== pendingPermissions.length;
        pendingPermissions = remainingPermissions;
        continue;
      }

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

      if (envelope.type === 'session.rewound') {
        rewoundSessionKeys.add(key);
        sessionsByServer = updateSessionStatusInMap(sessionsByServer, serverId, sid, 'idle', false);
        sessionsChanged = true;
        if (parkedBySession[key]) {
          if (parkedBySession === state.parkedBySession) parkedBySession = { ...parkedBySession };
          parkedBySession[key] = false;
          parkedChanged = true;
        }
        if (queuedPromptsBySession[key]?.length) {
          queuedPromptsBySession = { ...queuedPromptsBySession, [key]: [] };
          queueChanged = true;
        }
        if ((state.localQueuedPromptsBySession[key]?.length ?? 0) > 0 && !parkedQueueBySession[key]) {
          clearQueueDrainTimer(key);
          if (parkedQueueBySession === state.parkedQueueBySession) {
            parkedQueueBySession = { ...parkedQueueBySession };
          }
          parkedQueueBySession[key] = true;
          parkedQueueChanged = true;
        }
        const acc = getOrCreateAccumulator(key, state.configBySession[key] ?? null);
        if (acc.append(envelope)) touchedSessionKeys.add(key);
        continue;
      }

      if (envelope.type === 'turn.started') {
        if (!coveredBySnapshot && !(sessionsByServer[serverId] ?? []).some((session) => session.session_id === sid)) {
          serversMissingSessions.add(serverId);
        }
        sessionsByServer = updateSessionStatusInMap(sessionsByServer, serverId, sid, 'running', false);
        sessionsChanged = true;
        if (parkedBySession[key]) {
          if (parkedBySession === state.parkedBySession) parkedBySession = { ...parkedBySession };
          parkedBySession[key] = false;
          parkedChanged = true;
        }
        drainAttemptsByKey.delete(key);
        if (securityWarningBySession[key]) {
          if (securityWarningBySession === state.securityWarningBySession) {
            securityWarningBySession = { ...securityWarningBySession };
          }
          delete securityWarningBySession[key];
          securityWarningChanged = true;
        }
      } else if (envelope.type === 'turn.completed') {
        sessionsByServer = updateSessionStatusInMap(sessionsByServer, serverId, sid, 'idle', false);
        sessionsChanged = true;
        if (parkedBySession[key]) {
          if (parkedBySession === state.parkedBySession) parkedBySession = { ...parkedBySession };
          parkedBySession[key] = false;
          parkedChanged = true;
        }
        if (
          !coveredBySnapshot &&
          (state.localQueuedPromptsBySession[key]?.length ?? 0) > 0 &&
          !parkedQueueBySession[key]
        ) {
          idleSessionsForQueueDrain.add(key);
        }
        if (payload.checkpoint && typeof payload.checkpoint === 'object' && !Array.isArray(payload.checkpoint)) {
          recordCheckpoint(key, payload.checkpoint as Record<string, unknown>, envelope.ts);
        }
        if (!coveredBySnapshot) {
          markUnreadIfBackground(serverId, sid);
          if (
            sid &&
            state.activeServerId === serverId &&
            state.activeSessionId === sid &&
            (typeof document === 'undefined' || document.visibilityState === 'visible')
          ) {
            activeCompletedReadSeqs.set(
              key,
              Math.max(activeCompletedReadSeqs.get(key) ?? 0, envelope.seq || 0)
            );
          }
          if (isBackgroundTarget(serverId, sid)) {
            void tauri.showNativeNotification({
              title: '对话已完成',
              body: resolveSessionNoticeTitle(serverId, sid),
              tag: `turn-completed:${key}:${envelope.seq}`,
              urgency: 'normal',
            });
            if (state.soundCueEnabled) {
              playCue('completed', { enabled: true });
            }
          }
        }
      } else if (envelope.type === 'turn.checkpoint') {
        recordCheckpoint(key, payload, envelope.ts);
      } else if (envelope.type === 'turn.failed') {
        const errCode = String(payload.error_code ?? '');
        sessionsByServer = updateSessionStatusInMap(
          sessionsByServer,
          serverId,
          sid,
          errCode === 'CANCELLED' ? 'idle' : 'error',
          false
        );
        sessionsChanged = true;
        if (parkedBySession[key]) {
          if (parkedBySession === state.parkedBySession) parkedBySession = { ...parkedBySession };
          parkedBySession[key] = false;
          parkedChanged = true;
        }
        if (
          !coveredBySnapshot &&
          ((state.localQueuedPromptsBySession[key]?.length ?? 0) > 0 ||
            (queuedPromptsBySession[key]?.length ?? 0) > 0) &&
          !parkedQueueBySession[key]
        ) {
          clearQueueDrainTimer(key);
          if (parkedQueueBySession === state.parkedQueueBySession) {
            parkedQueueBySession = { ...parkedQueueBySession };
          }
          parkedQueueBySession[key] = true;
          parkedQueueChanged = true;
        }
        if (!coveredBySnapshot) {
          markUnreadIfBackground(serverId, sid);
          if (
            sid &&
            state.activeServerId === serverId &&
            state.activeSessionId === sid &&
            (typeof document === 'undefined' || document.visibilityState === 'visible')
          ) {
            activeCompletedReadSeqs.set(
              key,
              Math.max(activeCompletedReadSeqs.get(key) ?? 0, envelope.seq || 0)
            );
          }
          if (errCode !== 'CANCELLED' && isBackgroundTarget(serverId, sid)) {
            const detail = String(payload.message ?? payload.error ?? '').trim();
            const title = resolveSessionNoticeTitle(serverId, sid);
            void tauri.showNativeNotification({
              title: '对话执行失败',
              body: detail ? `${title}: ${detail}` : title,
              tag: `turn-failed:${key}:${envelope.seq}`,
              urgency: 'high',
            });
            if (state.soundCueEnabled) {
              playCue('failed', { enabled: true });
            }
          }
        }
      } else if (envelope.type === 'session.update') {
        const body = (payload.update && typeof payload.update === 'object'
          ? payload.update
          : payload) as Record<string, unknown>;
        const secWarning = extractSecurityWarning(payload, body);
        if (secWarning && securityWarningBySession[key] !== secWarning) {
          if (securityWarningBySession === state.securityWarningBySession) {
            securityWarningBySession = { ...securityWarningBySession };
          }
          securityWarningBySession[key] = secWarning;
          securityWarningChanged = true;
        }
        const kind = String(
          payload.kind ?? payload.sessionUpdate ?? body.kind ?? body.sessionUpdate ?? ''
        ).toLowerCase();
        if (kind === 'session_status') {
          const prevSess = (sessionsByServer[serverId] ?? []).find((s) => s.session_id === sid);
          const wasBusy =
            prevSess?.status === 'running' || prevSess?.status === 'waiting_permission';
          const rawStatus = String(body.status ?? payload.status ?? '').toLowerCase();
          const parked = Boolean(
            body.parked_waiting_subagents ??
              payload.parked_waiting_subagents ??
              body.parkedWaitingSubagents ??
              payload.parkedWaitingSubagents
          );
          const nextStatus: SessionSummary['status'] =
            rawStatus === 'running' ||
            rawStatus === 'waiting_permission' ||
            rawStatus === 'error' ||
            rawStatus === 'idle'
              ? rawStatus
              : parked
                ? 'idle'
                : 'running';
          sessionsByServer = updateSessionStatusInMap(
            sessionsByServer,
            serverId,
            sid,
            nextStatus,
            parked
          );
          sessionsChanged = true;
          if (parkedBySession === state.parkedBySession) parkedBySession = { ...parkedBySession };
          parkedBySession[key] = parked;
          parkedChanged = true;
          touchedSessionKeys.add(key);
          if (
            !coveredBySnapshot &&
            wasBusy &&
            nextStatus === 'idle' &&
            !parked &&
            (state.localQueuedPromptsBySession[key]?.length ?? 0) > 0 &&
            !parkedQueueBySession[key]
          ) {
            idleSessionsForQueueDrain.add(key);
          }
        }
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
    if (metricsChanged) {
      patch.metricsBySession = metricsBySession;
    }
    if (parkedChanged) {
      patch.parkedBySession = parkedBySession;
    }
    if (permsChanged) {
      patch.pendingPermissions = pendingPermissions;
    }
    if (queueChanged) {
      patch.queuedPromptsBySession = queuedPromptsBySession;
    }
    if (parkedQueueChanged) {
      patch.parkedQueueBySession = parkedQueueBySession;
    }
    if (securityWarningChanged) {
      patch.securityWarningBySession = securityWarningBySession;
    }
    if (unreadChanged) {
      patch.unreadBySession = unreadBySession;
    }
    if (checkpointsChanged) {
      patch.checkpointsBySession = checkpointsBySession;
    }

    if (serversEpochReset.size > 0) {
      let nextChatItems = patch.chatItemsBySession ?? state.chatItemsBySession;
      for (const srvId of serversEpochReset) {
        nextChatItems = omitServerKeyPrefix(nextChatItems, srvId);
        for (const tk of Array.from(touchedSessionKeys)) {
          if (tk.startsWith(`${srvId}::`)) touchedSessionKeys.delete(tk);
        }
      }
      if (nextChatItems !== (patch.chatItemsBySession ?? state.chatItemsBySession)) {
        patch.chatItemsBySession = nextChatItems;
      }
    }

    if (touchedSessionKeys.size > 0) {
      const baseItems = patch.chatItemsBySession ?? state.chatItemsBySession;
      let nextItems = baseItems;
      let itemsDirty = false;
      const baseConfigs = state.configBySession;
      let nextConfigs = baseConfigs;
      let configsDirty = false;
      let nextTemplates = state.configTemplateByServer;
      let templatesChanged = false;
      let nextCommandsTemplates = state.commandsTemplateByServer;
      let commandsTemplatesChanged = false;
      const baseCommands = state.commandsBySession;
      let nextCommands = baseCommands;
      let commandsDirty = false;
      const baseUsage = state.contextUsageBySession;
      let nextUsage = baseUsage;
      let usageDirty = false;
      const baseMetrics = patch.metricsBySession ?? state.metricsBySession;
      let nextMetrics = baseMetrics;
      let metricsDirty = false;
      const baseActivity = state.activityBySession;
      let nextActivity = baseActivity;
      let activityDirty = false;
      const baseParked = patch.parkedBySession ?? state.parkedBySession;
      let nextParked = baseParked;
      let parkedDirty = false;
      let nextSessions = patch.sessionsByServer ?? state.sessionsByServer;

      for (const key of touchedSessionKeys) {
        const acc = accumulators.get(key);
        if (!acc) continue;
        const [srvId, sid] = parseSessionKey(key);
        let sess = (nextSessions[srvId] ?? []).find((s) => s.session_id === sid);
        const accStatus = acc.latestSessionStatus;
        if (accStatus && sess) {
          const hasPendingPerm = pendingPermissions.some(
            (p) => p.server_id === srvId && p.session_id === sid
          );
          const effectiveAccStatus =
            hasPendingPerm && accStatus.status === 'running'
              ? 'waiting_permission'
              : accStatus.status;
          if (
            sess.status !== effectiveAccStatus ||
            Boolean(sess.parked_waiting_subagents) !== accStatus.parkedWaitingSubagents
          ) {
            nextSessions = updateSessionStatusInMap(
              nextSessions,
              srvId,
              sid,
              effectiveAccStatus,
              accStatus.parkedWaitingSubagents
            );
            patch.sessionsByServer = nextSessions;
            sessionsChanged = true;
            sess = (nextSessions[srvId] ?? []).find((s) => s.session_id === sid);
          }
          if (nextParked[key] !== accStatus.parkedWaitingSubagents) {
            if (!parkedDirty) {
              nextParked = { ...baseParked };
              parkedDirty = true;
            }
            nextParked[key] = accStatus.parkedWaitingSubagents;
          }
        }
        const isIdle = sess
          ? sess.status === 'idle' || sess.status === 'error' || Boolean(sess.parked_waiting_subagents)
          : Boolean(nextParked[key]);
        const opts = optimisticBySession.get(key) ?? [];
        const remainingOpts = opts.filter((o) => !acc.isConfirmedByServer(o));
        if (remainingOpts.length !== opts.length) {
          optimisticBySession.set(key, remainingOpts);
        }
        const snap = acc.snapshot(remainingOpts, isIdle);
        if (snap.items !== nextItems[key]) {
          if (!itemsDirty) {
            nextItems = { ...baseItems };
            itemsDirty = true;
          }
          nextItems[key] = snap.items;
        }
        if (snap.latestConfig) {
          const prevConfig = nextConfigs[key];
          const configRefChanged = snap.latestConfig !== prevConfig;
          if (configRefChanged) {
            if (!configsDirty) {
              nextConfigs = { ...baseConfigs };
              configsDirty = true;
            }
            nextConfigs[key] = snap.latestConfig;
          }
          if (srvId && (configRefChanged || !nextTemplates[srvId])) {
            const normalizedTpl = normalizeConfigTemplate(snap.latestConfig);
            if (normalizedTpl && !areConfigTemplatesEqual(nextTemplates[srvId], normalizedTpl)) {
              const updated: Record<string, SessionConfigOptions> = {};
              for (const [k, v] of Object.entries(nextTemplates)) {
                if (k !== srvId) updated[k] = v;
              }
              updated[srvId] = normalizedTpl;
              nextTemplates = capConfigTemplateMap(updated);
              templatesChanged = true;
            }
          }
        }
        if (snap.latestCommands && snap.latestCommands.length > 0) {
          const prevCommands = nextCommands[key];
          const commandsRefChanged = snap.latestCommands !== prevCommands;
          if (commandsRefChanged) {
            if (!commandsDirty) {
              nextCommands = { ...baseCommands };
              commandsDirty = true;
            }
            nextCommands[key] = snap.latestCommands;
          }
          if (srvId && (commandsRefChanged || !nextCommandsTemplates[srvId])) {
            const normalizedCmds = normalizeCommandsTemplate(snap.latestCommands);
            if (
              normalizedCmds &&
              !areCommandsTemplatesEqual(nextCommandsTemplates[srvId], normalizedCmds)
            ) {
              const updated: Record<string, SlashCommandItem[]> = {};
              for (const [k, v] of Object.entries(nextCommandsTemplates)) {
                if (k !== srvId) updated[k] = v;
              }
              updated[srvId] = normalizedCmds;
              nextCommandsTemplates = capCommandsTemplateMap(updated);
              commandsTemplatesChanged = true;
            }
          }
        }
        if (snap.latestContextUsage) {
          if (snap.latestContextUsage !== nextUsage[key]) {
            if (!usageDirty) {
              nextUsage = { ...baseUsage };
              usageDirty = true;
            }
            nextUsage[key] = snap.latestContextUsage;
          }
        } else if (acc.hasRewindUsage && key in nextUsage) {
          if (!usageDirty) {
            nextUsage = { ...baseUsage };
            usageDirty = true;
          }
          delete nextUsage[key];
        }
        if (snap.latestSessionMetrics) {
          if (snap.latestSessionMetrics !== nextMetrics[key]) {
            if (!metricsDirty) {
              nextMetrics = { ...baseMetrics };
              metricsDirty = true;
            }
            nextMetrics[key] = snap.latestSessionMetrics;
          }
        } else if (acc.hasRewindMetrics && key in nextMetrics) {
          if (!metricsDirty) {
            nextMetrics = { ...baseMetrics };
            metricsDirty = true;
          }
          delete nextMetrics[key];
        }
        if (snap.latestAgentActivity && snap.latestAgentActivity !== nextActivity[key]) {
          if (!activityDirty) {
            nextActivity = { ...baseActivity };
            activityDirty = true;
          }
          nextActivity[key] = snap.latestAgentActivity;
        }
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

      if (itemsDirty) patch.chatItemsBySession = nextItems;
      if (configsDirty) patch.configBySession = nextConfigs;
      if (templatesChanged) {
        patch.configTemplateByServer = nextTemplates;
        if (!state.demoMode) {
          saveConfigTemplateByServer(nextTemplates);
        }
      }
      if (commandsTemplatesChanged) {
        patch.commandsTemplateByServer = nextCommandsTemplates;
        if (!state.demoMode) {
          saveCommandsTemplateByServer(nextCommandsTemplates);
        }
      }
      if (commandsDirty) patch.commandsBySession = nextCommands;
      if (usageDirty) patch.contextUsageBySession = nextUsage;
      if (metricsDirty) patch.metricsBySession = nextMetrics;
      if (activityDirty) patch.activityBySession = nextActivity;
      if (parkedDirty) patch.parkedBySession = nextParked;
    }

    let nextActiveSessionId: string | null = null;
    if (deletedSessionKeys.size > 0) {
      const purged = buildPurgedSessionsPatch(state, deletedSessionKeys, patch);
      Object.assign(patch, purged);
      if (state.activeSessionId && deletedSessionKeys.has(sessionKey(state.activeServerId, state.activeSessionId))) {
        const picked = pickDefaultVisibleSession(
          state.activeServerId,
          sessionsByServer[state.activeServerId] ?? [],
          purged.activityBySession ?? state.activityBySession,
          state.childSessionRegistry
        );
        nextActiveSessionId = picked?.session_id ?? null;
        const nextThreadKey = composerThreadKey(state.activeServerId, nextActiveSessionId);
        patch.activeSessionId = nextActiveSessionId;
        patch.parentBreadcrumb = null;
        patch.stagedAttachments = (purged.stagedAttachmentsBySession ?? state.stagedAttachmentsBySession)[nextThreadKey] ?? [];
        patch.btwCard = (purged.btwCardBySession ?? state.btwCardBySession)[nextThreadKey] ?? null;
      }
    }

    if (Object.keys(patch).length > 0) {
      if (
        sessionsChanged &&
        !(patch.activeSessionId === undefined ? state.activeSessionId : patch.activeSessionId) &&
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

    if (nextActiveSessionId) {
      void get().selectSession(state.activeServerId, nextActiveSessionId);
    }

    for (const rk of rewoundSessionKeys) {
      const [srvId, sid] = parseSessionKey(rk);
      if (srvId && sid) {
        void get().reloadSessionEvents(srvId, sid);
      }
    }

    for (const srvId of serversReadyTransition) {
      void get().syncServerProjectsAndSessions(srvId, { forceSync: true });
    }
    for (const srvId of serversMissingSessions) {
      if (serversReadyTransition.has(srvId) || legacySessionRefreshes.has(srvId)) continue;
      const refresh = get().syncServerProjectsAndSessions(srvId).finally(() => {
        if (legacySessionRefreshes.get(srvId) === refresh) legacySessionRefreshes.delete(srvId);
      });
      legacySessionRefreshes.set(srvId, refresh);
    }
    const serversNeedingResync = new Set([...serversSyncTruncated, ...serversEpochReset]);
    for (const srvId of serversNeedingResync) {
      if (!serversEpochReset.has(srvId) || serversSyncTruncated.has(srvId)) {
        void get().syncServerProjectsAndSessions(srvId);
      }
      const current = get();
      if (current.activeServerId === srvId && current.activeSessionId) {
        void current.reloadSessionEvents(srvId, current.activeSessionId);
      }
    }
    for (const [rk, completedSeq] of activeCompletedReadSeqs.entries()) {
      const [srvId, sid] = parseSessionKey(rk);
      if (srvId && sid) {
        void get().markSessionRead(srvId, sid, completedSeq > 0 ? { seq: completedSeq } : undefined);
      }
    }
    for (const dk of idleSessionsForQueueDrain) {
      const sep = dk.indexOf('::');
      if (sep > 0) {
        scheduleLocalQueueDrain(dk.slice(0, sep), dk.slice(sep + 2), 0);
      }
    }
    for (const srvId of serversMissingProjects) {
      if (!serversReadyTransition.has(srvId) && !serversMissingSessions.has(srvId)) {
        void get().refreshProjectsOnly(srvId);
      }
    }
  };

  // Bounded single-flight auto-drain for persisted local per-thread queue entries
  // (adapted from NousResearch/hermes-agent use-composer-queue.ts @ 2c696ead, MIT).
  const scheduleLocalQueueDrain = (serverId: string, sessionId: string, delayMs: number) => {
    const key = sessionKey(serverId, sessionId);
    clearQueueDrainTimer(key);
    const run = () => {
      drainTimersByKey.delete(key);
      void drainNextLocalQueuedPrompt(serverId, sessionId);
    };
    if (delayMs <= 0) {
      run();
      return;
    }
    drainTimersByKey.set(key, setTimeout(run, delayMs));
  };

  const drainNextLocalQueuedPrompt = async (serverId: string, sessionId: string) => {
    const key = sessionKey(serverId, sessionId);
    if (drainingQueueKeys.has(key) || promotingQueueKeys.has(key)) return;
    const snapshot = get();
    if (snapshot.parkedQueueBySession[key]) return;
    const queue = snapshot.localQueuedPromptsBySession[key] ?? [];
    if (queue.length === 0) return;
    if (!isSessionCurrentlyIdle(serverId, sessionId)) return;

    const [head, ...rest] = queue;
    drainingQueueKeys.add(key);
    const nextMap = { ...snapshot.localQueuedPromptsBySession };
    if (rest.length > 0) nextMap[key] = rest;
    else delete nextMap[key];
    set({ localQueuedPromptsBySession: nextMap });
    savePersistedQueues(nextMap);

    let ok = false;
    try {
      const latest = get();
      if (latest.demoMode || (latest.activeServerId === serverId && latest.activeSessionId === sessionId)) {
        ok = await latest.sendPrompt(head.text, 'auto');
      } else {
        const target = getTarget(latest.servers, serverId);
        if (target) {
          await bridgeClient.sendPrompt(target, sessionId, { text: head.text, mode: 'auto' });
          ok = true;
        }
      }
    } catch {
      ok = false;
    } finally {
      drainingQueueKeys.delete(key);
    }

    if (ok) {
      drainAttemptsByKey.delete(key);
      return;
    }

    const attempt = (drainAttemptsByKey.get(key) ?? 0) + 1;
    set((s) => {
      const current = s.localQueuedPromptsBySession[key] ?? [];
      const restored = current.some((q) => q.queue_id === head.queue_id)
        ? current
        : [head, ...current];
      const restoredMap = { ...s.localQueuedPromptsBySession, [key]: restored };
      savePersistedQueues(restoredMap);
      return {
        localQueuedPromptsBySession: restoredMap,
        ...(attempt >= MAX_AUTO_DRAIN_ATTEMPTS
          ? { parkedQueueBySession: { ...s.parkedQueueBySession, [key]: true } }
          : {}),
      };
    });

    if (attempt >= MAX_AUTO_DRAIN_ATTEMPTS) {
      drainAttemptsByKey.delete(key);
      get().pushToast({
        kind: 'warning',
        title: '排队消息自动发送失败，已暂停队列',
        detail: `已连续重试 ${MAX_AUTO_DRAIN_ATTEMPTS} 次，可手动点击继续或立即发送。`,
      });
      return;
    }
    drainAttemptsByKey.set(key, attempt);
    scheduleLocalQueueDrain(serverId, sessionId, computeAutoDrainDelayMs(attempt));
  };

  const initialLayout = loadPersistedLayout();

  return {
    demoMode: false,
    isTauriEnv: tauri.isTauri(),
    preferences: { close_to_tray: true, launch_at_login: false, theme: 'system' },
    resolvedTheme: resolveTheme('system'),
    soundCueEnabled: loadSoundCueEnabled(),
    windowsProxy: null,

    sidebarWidth: initialLayout.sidebarWidth,
    sidebarCollapsed: !initialLayout.sidebarOpen,
    rightPaneOpen: initialLayout.rightPaneOpen,
    rightPaneWidth: initialLayout.rightPaneWidth,
    rightPaneTab: initialLayout.rightPaneTab,
    rightPaneFilesSubTab: 'files',
    terminalOpen: false,
    terminalHeight: initialLayout.terminalHeight,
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
    childInspector: null,
    childSessionRegistry: loadChildSessionRegistry(),

    lastProjectByServer: loadLastProjectByServer(),
    lastModelConfigByServer: loadLastModelConfigByServer(),
    configTemplateByServer: loadConfigTemplateByServer(),
    commandsTemplateByServer: loadCommandsTemplateByServer(),
    draftProjectId: PROJECT_FILTER_NONE,
    draftProjectManuallySelected: false,
    draftModelManuallySelected: false,
    draftMode: null,
    draftAutoApproveAll: false,
    draftSandbox: false,
    draftWorktreePath: null,
    draftAdditionalDirs: [],
    composerFocusNonce: 0,
    composerDraftText: '',
    composerDraftNonce: 0,
    pendingComposerInsert: null,

    chatItemsBySession: {},
    configBySession: {},
    commandsBySession: {},
    contextUsageBySession: {},
    metricsBySession: {},
    activityBySession: {},
    queuedPromptsBySession: {},
    localQueuedPromptsBySession: loadPersistedQueues(),
    parkedQueueBySession: {},
    securityWarningBySession: {},
    unreadBySession: {},
    checkpointsBySession: {},
    worktreesByProject: {},
    gitBranchesByProject: {},
    unsupportedCapabilitiesByServer: {},
    branchesBySession: {},
    parkedBySession: {},
    btwCardBySession: {},
    btwCard: null,
    pendingPermissions: [],
    globalAutoApproveByServer: {},

    stagedAttachmentsBySession: {},
    stagedAttachments: [],
    pendingDraftMessage: null,
    isSendingPrompt: false,
    localPromptSend: null,

    gitStatus: null,
    diffFiles: [],
    gitDiffTruncated: false,
    diffStaged: false,
    diffViewMode: 'unified',
    selectedDiffPath: null,
    gitLog: [],
    selectedCommitDiff: null,
    fileTreeByPath: {},
    workspaceFileIndex: [],
    currentTreePath: '',
    selectedFile: null,
    selectedFileHighlight: null,
    selectedFileFocusNonce: 0,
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
      const persistedLastModelConfig = loadLastModelConfigByServer();
      const persistedConfigTemplates = loadConfigTemplateByServer();
      const persistedCommandsTemplates = loadCommandsTemplateByServer();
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
        lastModelConfigByServer: persistedLastModelConfig,
        configTemplateByServer: persistedConfigTemplates,
        commandsTemplateByServer: persistedCommandsTemplates,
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
        const [winProxy, demoData] = await Promise.all([
          tauri.getWindowsProxyStatus(),
          loadDemoFixtures(),
        ]);
        const {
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
        } = demoData;
        const chatItemsBySession: Record<string, ChatItem[]> = {};
        const configBySession: Record<string, SessionConfigOptions> = {};
        const commandsBySession: Record<string, SlashCommandItem[]> = {};
        const contextUsageBySession: Record<string, ContextUsage> = {};
        const metricsBySession: Record<string, SessionMetrics> = {};
        const activityBySession: Record<string, AgentActivity> = {};

        for (const [k, events] of Object.entries(DEMO_EVENTS_BY_SESSION)) {
          const acc = getOrCreateAccumulator(k, DEMO_CONFIG_OPTIONS);
          acc.reset(events, DEMO_CONFIG_OPTIONS);
          const snap = acc.snapshot([], k !== 'local::sess_proxy_01' && k !== 'srv_linux_gpu::sess_gpu_01');
          chatItemsBySession[k] = snap.items;
          configBySession[k] = DEMO_CONFIG_OPTIONS;
          commandsBySession[k] = DEMO_SLASH_COMMANDS;
          if (snap.latestSessionMetrics) metricsBySession[k] = snap.latestSessionMetrics;
        }

        for (const [srvId, sessions] of Object.entries(DEMO_SESSIONS_BY_SERVER)) {
          for (const s of sessions) {
            const k = sessionKey(srvId, s.session_id);
            if (s.context_usage) contextUsageBySession[k] = s.context_usage;
            if (s.metrics) metricsBySession[k] = s.metrics;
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

        const demoTemplates: Record<string, SessionConfigOptions> = {};
        const demoCommandsTemplates: Record<string, SlashCommandItem[]> = {};
        for (const srv of DEMO_SERVERS) {
          demoTemplates[srv.id] = DEMO_CONFIG_OPTIONS;
          demoCommandsTemplates[srv.id] = DEMO_SLASH_COMMANDS;
        }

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
          draftModelManuallySelected: false,
          draftMode: null,
          draftAutoApproveAll: false,
          draftSandbox: false,
          draftWorktreePath: null,
          draftAdditionalDirs: [],
          chatItemsBySession,
          configBySession,
          configTemplateByServer: demoTemplates,
          commandsTemplateByServer: demoCommandsTemplates,
          commandsBySession,
          contextUsageBySession,
          metricsBySession,
          activityBySession,
          queuedPromptsBySession: DEMO_QUEUED_PROMPTS,
          localQueuedPromptsBySession: loadPersistedQueues(),
          parkedQueueBySession: {},
          securityWarningBySession: {},
          unreadBySession: {},
          checkpointsBySession: {},
          worktreesByProject: {},
          gitBranchesByProject: {},
          unsupportedCapabilitiesByServer: {},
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
        tauri.onBridgeWsState((payload) => {
          const { server_id, state, error } = payload;
          const rotated = isTokenRotatedWsState(payload);
          if (rotated) {
            wsConnectedByServer.delete(server_id);
            wsPendingConnByServer.delete(server_id);
            cancelReconnect(server_id);
            clearAgyReadyPoll(server_id);
            const srv = get().servers.find((item) => item.id === server_id);
            if (!srv) return;
            if (srv.isLocal && !localTokenRefreshInFlight.has(server_id) && !localTokenRefreshAttempted.has(server_id)) {
              localTokenRefreshInFlight.add(server_id);
              localTokenRefreshAttempted.add(server_id);
              set((s) => ({
                servers: s.servers.map((item) =>
                  item.id === server_id
                    ? { ...item, connectionState: 'reconnecting', error: null }
                    : item
                ),
              }));
              void tauri
                .getLocalBridgeInfo()
                .then(async (fresh) => {
                  const latestSrv = get().servers.find((item) => item.id === server_id);
                  if (!latestSrv) return;
                  const nextToken = (fresh.token ?? '').trim();
                  const nextBaseUrl = (fresh.local_url || latestSrv.baseUrl).trim();
                  if (!nextToken || !nextBaseUrl) {
                    set((s) => ({
                      servers: s.servers.map((item) =>
                        item.id === server_id
                          ? { ...item, connectionState: 'auth_error', error: TOKEN_ROTATED_REMOTE_MESSAGE }
                          : item
                      ),
                    }));
                    return;
                  }
                  const mergedRemoteUrls = Array.from(
                    new Set(
                      [...(fresh.remote_urls ?? []), fresh.remote_url].filter((u): u is string =>
                        Boolean(u && u.trim())
                      )
                    )
                  );
                  set((s) => ({
                    servers: s.servers.map((item) =>
                      item.id === server_id
                        ? {
                            ...item,
                            baseUrl: nextBaseUrl,
                            remoteUrl: fresh.remote_url || item.remoteUrl,
                            remoteUrls: mergedRemoteUrls.length > 0 ? mergedRemoteUrls : item.remoteUrls,
                            token: nextToken,
                            pairingUri: fresh.pairing_uri || item.pairingUri,
                            error: null,
                          }
                        : item
                    ),
                  }));
                  const target = getTarget(get().servers, server_id);
                  if (target) {
                    await connectServerWs(
                      server_id,
                      target,
                      getServerLastAckedSeq(server_id) || initialStreamSeqByServer.get(server_id),
                      { force: true }
                    );
                  }
                })
                .catch(() => {
                  set((s) => ({
                    servers: s.servers.map((item) =>
                      item.id === server_id
                        ? { ...item, connectionState: 'auth_error', error: TOKEN_ROTATED_REMOTE_MESSAGE }
                        : item
                    ),
                  }));
                })
                .finally(() => {
                  localTokenRefreshInFlight.delete(server_id);
                });
              return;
            }
            set((s) => ({
              servers: s.servers.map((item) =>
                item.id === server_id
                  ? {
                      ...item,
                      connectionState: 'auth_error',
                      error: TOKEN_ROTATED_REMOTE_MESSAGE,
                    }
                  : item
              ),
            }));
            return;
          }

          const normalized = normalizeWsState(state);
          if (normalized === 'connected') {
            const pending = wsPendingConnByServer.get(server_id);
            const srv = get().servers.find((item) => item.id === server_id);
            if (pending) {
              wsConnectedByServer.set(server_id, pending);
            } else if (srv) {
              wsConnectedByServer.set(server_id, { baseUrl: srv.baseUrl, token: srv.token });
            }
            localTokenRefreshAttempted.delete(server_id);
          } else {
            wsConnectedByServer.delete(server_id);
          }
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
          server_name: '本地',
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
        name:
          localBridge.server_name && localBridge.server_name !== 'This PC'
            ? `此电脑（${localBridge.server_name}）`
            : '此电脑（本地）',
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

      // Kick off remote servers in the background so slow/unreachable Tailscale/LAN nodes
      // never block initial load and selection of the local cached workspace.
      for (const remote of remoteManaged) {
        void get().refreshServer(remote.id);
      }
      await get().refreshServer('local');

      // Auto-select first visible session on active local server, or prepare Draft Canvas
      const postInit = get();
      if (postInit.activeServerId !== 'local' || postInit.activeSessionId) {
        return;
      }
      const localSessions = postInit.sessionsByServer['local'] ?? [];
      const localProjects = postInit.projectsByServer['local'] ?? [];
      const defaultLocal = pickDefaultVisibleSession(
        'local',
        localSessions,
        postInit.activityBySession,
        postInit.childSessionRegistry
      );
      if (defaultLocal) {
        await get().selectSession('local', defaultLocal.session_id);
      } else {
        const nextDraft = postInit.draftProjectManuallySelected
          ? postInit.draftProjectId
          : resolveDefaultDraftProjectId(
              'local',
              localProjects,
              localSessions,
              postInit.lastProjectByServer
            );
        if (!postInit.draftProjectManuallySelected) {
          set({ draftProjectId: nextDraft });
        }
        get().scheduleDraftPrewarm('local', {
          projectId: nextDraft,
          sandbox: postInit.draftSandbox,
        });
      }
    },

    dispose: () => {
      for (const fn of unlisteners) fn();
      unlisteners = [];
      for (const t of reconnectTimers.values()) clearTimeout(t);
      reconnectTimers.clear();
      clearDraftPrewarmTimer();
      clearQueueDrainTimer();
      prewarmUnsupportedServers.clear();
      fileIndexUnsupportedServers.clear();
      projectFileIndexCache.clear();
      drainingQueueKeys.clear();
      promotingQueueKeys.clear();
      drainAttemptsByKey.clear();
      optimisticBySession.clear();
      sessionHistoryLoads.clear();
      initialStreamSeqByServer.clear();
      snapshotSeqByServer.clear();
      lastAckedSeqByServer.clear();
      dbEpochByServer.clear();
      serverEpochGenerationByServer.clear();
      serverRefreshLoads.clear();
      dbEpochHydrated = false;
      wsPendingConnByServer.clear();
      wsConnectedByServer.clear();
      localTokenRefreshAttempted.clear();
      localTokenRefreshInFlight.clear();
      lastDraftSendSessionByServer.clear();
      clearAgyReadyPoll();
      legacySessionRefreshes.clear();
      asyncReqSeq.rightPane += 1;
      asyncReqSeq.treePath += 1;
      asyncReqSeq.openFile += 1;
      asyncReqSeq.commitDiff += 1;
      asyncReqSeq.quota += 1;
      asyncReqSeq.ecosystem += 1;
      const curState = get();
      const revoked = new Set<StagedAttachment>();
      for (const list of Object.values(curState.stagedAttachmentsBySession)) {
        for (const item of list) revoked.add(item);
      }
      for (const item of curState.stagedAttachments) revoked.add(item);
      revokeAttachmentUrls(Array.from(revoked));
      wsBatcher?.clear();
      set({
        localPromptSend: null,
        stagedAttachments: [],
        stagedAttachmentsBySession: {},
        btwCard: null,
        btwCardBySession: {},
      });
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
          title: '保存偏好设置失败',
          detail: (err as Error).message,
        });
      }
    },

    setSoundCueEnabled: (enabled) => {
      saveSoundCueEnabled(enabled);
      set({ soundCueEnabled: enabled });
    },

    setSidebarWidth: (w) => {
      set({ sidebarWidth: Math.min(420, Math.max(210, w)) });
      schedulePersistLayout(get());
    },
    setSidebarCollapsed: (collapsed) => {
      set({ sidebarCollapsed: collapsed });
      schedulePersistLayout(get());
    },
    setRightPaneOpen: (open) => {
      set({ rightPaneOpen: open });
      schedulePersistLayout(get());
      if (open) void get().refreshRightPane();
    },
    setRightPaneWidth: (w) => {
      set({ rightPaneWidth: Math.min(620, Math.max(280, w)) });
      schedulePersistLayout(get());
    },
    setRightPaneTab: (tab) => {
      set({ rightPaneTab: tab, rightPaneOpen: true });
      schedulePersistLayout(get());
      void get().refreshRightPane();
    },
    setRightPaneFilesSubTab: (subTab, opts) => {
      if (opts?.openPane) {
        set({ rightPaneFilesSubTab: subTab, rightPaneTab: 'files', rightPaneOpen: true });
        schedulePersistLayout(get());
        void get().refreshRightPane();
        return;
      }
      set({ rightPaneFilesSubTab: subTab });
    },
    setTerminalOpen: (open) => set({ terminalOpen: open }),
    setTerminalHeight: (h) => {
      set({ terminalHeight: Math.min(480, Math.max(140, h)) });
      schedulePersistLayout(get());
    },
    setActiveModal: (modal) => {
      set({ activeModal: modal, missionControlOpen: false });
      if (modal === 'quota') void get().refreshQuota(false);
      if (modal === 'ecosystem') void get().refreshEcosystem();
      if (modal === 'settings') {
        void get().refreshProxyStatus();
        void get().refreshSystemPermissions();
      }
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

    focusComposer: () =>
      set((s) => ({
        composerFocusNonce: s.composerFocusNonce + 1,
      })),

    injectComposerDraft: (text) =>
      set((s) => ({
        composerDraftText: text,
        composerDraftNonce: s.composerDraftNonce + 1,
        composerFocusNonce: s.composerFocusNonce + 1,
      })),

    insertComposerReference: (ref) => {
      if (!ref) return;
      set((s) => ({
        pendingComposerInsert: {
          text: ref,
          nonce: (s.pendingComposerInsert?.nonce ?? 0) + 1,
        },
        composerFocusNonce: s.composerFocusNonce + 1,
      }));
    },

    clearSessionUnread: (serverId, sessionId) => {
      const key = sessionKey(serverId, sessionId);
      set((s) => {
        const prevList = s.sessionsByServer[serverId] ?? [];
        const curSess = prevList.find((item) => item.session_id === sessionId);
        const nextList = curSess
          ? applySessionReadFields(prevList, sessionId, {
              has_unread: false,
              ...(typeof curSess.latest_seq === 'number' &&
              curSess.latest_seq > (curSess.last_read_seq ?? 0)
                ? { last_read_seq: curSess.latest_seq }
                : {}),
              ...(curSess.attention_state === 'unread_done' ? { attention_state: 'idle' } : {}),
            })
          : prevList;
        const hadUnreadFlag = Boolean(s.unreadBySession[key]);
        if (!hadUnreadFlag && nextList === prevList) return {};
        const nextUnread = hadUnreadFlag ? { ...s.unreadBySession } : s.unreadBySession;
        if (hadUnreadFlag) delete nextUnread[key];
        return {
          ...(hadUnreadFlag ? { unreadBySession: nextUnread } : {}),
          ...(nextList !== prevList
            ? { sessionsByServer: { ...s.sessionsByServer, [serverId]: nextList } }
            : {}),
        };
      });
    },

    markSessionRead: async (serverId, sessionId, opts) => {
      if (!serverId || !sessionId) return;
      const key = sessionKey(serverId, sessionId);
      const before = get();
      const existingSess = (before.sessionsByServer[serverId] ?? []).find(
        (s) => s.session_id === sessionId
      );
      const wasLocallyUnread = Boolean(before.unreadBySession[key]);
      const hadServerUnread = Boolean(
        existingSess &&
          (existingSess.has_unread ||
            existingSess.attention_state === 'unread_done' ||
            (typeof existingSess.latest_seq === 'number' &&
              typeof existingSess.last_read_seq === 'number' &&
              existingSess.latest_seq > existingSess.last_read_seq))
      );
      const desiredSeq =
        typeof opts?.seq === 'number' && opts.seq > 0
          ? Math.max(opts.seq, existingSess?.latest_seq ?? 0)
          : Math.max(existingSess?.latest_seq ?? 0, accumulators.get(key)?.currentMaxSeq() ?? 0);

      // Optimistically clear local unread indicator right away.
      set((s) => {
        const prevList = s.sessionsByServer[serverId] ?? [];
        const curSess = prevList.find((item) => item.session_id === sessionId);
        const nextList = curSess
          ? applySessionReadFields(prevList, sessionId, {
              has_unread: false,
              ...(desiredSeq > (curSess.last_read_seq ?? 0) ? { last_read_seq: desiredSeq } : {}),
              ...(curSess.attention_state === 'unread_done' ? { attention_state: 'idle' } : {}),
            })
          : prevList;
        const hasFlag = Boolean(s.unreadBySession[key]);
        if (!hasFlag && nextList === prevList) return {};
        const nextUnread = hasFlag ? { ...s.unreadBySession } : s.unreadBySession;
        if (hasFlag) delete nextUnread[key];
        return {
          ...(hasFlag ? { unreadBySession: nextUnread } : {}),
          ...(nextList !== prevList
            ? { sessionsByServer: { ...s.sessionsByServer, [serverId]: nextList } }
            : {}),
        };
      });

      if (before.demoMode || sessionReadUnsupportedServers.has(serverId)) return;

      const prevSent = lastSentReadSeqBySession.get(key) ?? -1;
      if (!opts?.force) {
        if (desiredSeq > 0 && desiredSeq <= prevSent) return;
        if (desiredSeq === 0 && prevSent === 0 && !wasLocallyUnread && !hadServerUnread) return;
      }

      const existingTimer = markReadTimers.get(key);
      if (existingTimer !== undefined) {
        clearTimeout(existingTimer);
        markReadTimers.delete(key);
      }

      const flush = async () => {
        const latestState = get();
        if (latestState.demoMode || sessionReadUnsupportedServers.has(serverId)) return;
        const target = getTarget(latestState.servers, serverId);
        if (!target) return;
        const latestSess = (latestState.sessionsByServer[serverId] ?? []).find(
          (s) => s.session_id === sessionId
        );
        const seqToSend = Math.max(
          desiredSeq,
          latestSess?.latest_seq ?? 0,
          accumulators.get(key)?.currentMaxSeq() ?? 0
        );
        const alreadySent = lastSentReadSeqBySession.get(key) ?? -1;
        if (!opts?.force && seqToSend > 0 && seqToSend <= alreadySent) return;
        const readGeneration = readCursorGenerationByServer.get(serverId) ?? {};
        readCursorGenerationByServer.set(serverId, readGeneration);
        lastSentReadSeqBySession.set(key, seqToSend);
        try {
          const res = await bridgeClient.markSessionRead(
            target,
            sessionId,
            seqToSend > 0 ? seqToSend : undefined
          );
          if (readCursorGenerationByServer.get(serverId) !== readGeneration) return;
          if (
            typeof res.last_read_seq === 'number' &&
            res.last_read_seq > (lastSentReadSeqBySession.get(key) ?? -1)
          ) {
            lastSentReadSeqBySession.set(key, res.last_read_seq);
          }
          set((s) => {
            const prevList = s.sessionsByServer[serverId] ?? [];
            const nextList = applySessionReadFields(prevList, sessionId, {
              last_read_seq: res.last_read_seq,
              latest_seq: res.latest_seq,
              has_unread: res.has_unread,
              pending_permission_count: res.pending_permission_count,
              attention_state: res.attention_state,
            });
            const mergedSession = nextList.find((item) => item.session_id === sessionId);
            const clearFlag = mergedSession?.has_unread === false && Boolean(s.unreadBySession[key]);
            if (nextList === prevList && !clearFlag) return {};
            const nextUnread = clearFlag ? { ...s.unreadBySession } : s.unreadBySession;
            if (clearFlag) delete nextUnread[key];
            return {
              ...(clearFlag ? { unreadBySession: nextUnread } : {}),
              ...(nextList !== prevList
                ? { sessionsByServer: { ...s.sessionsByServer, [serverId]: nextList } }
                : {}),
            };
          });
        } catch (err) {
          if (readCursorGenerationByServer.get(serverId) !== readGeneration) return;
          const status =
            err instanceof BridgeApiError
              ? err.status
              : typeof (err as { status?: unknown })?.status === 'number'
                ? (err as { status: number }).status
                : 0;
          if (status === 404 || status === 405 || status === 501) {
            sessionReadUnsupportedServers.add(serverId);
            return;
          }
          if (lastSentReadSeqBySession.get(key) === seqToSend) {
            if (alreadySent >= 0) lastSentReadSeqBySession.set(key, alreadySent);
            else lastSentReadSeqBySession.delete(key);
          }
        }
      };

      if (opts?.immediate) {
        await flush();
        return;
      }

      const timer = setTimeout(() => {
        markReadTimers.delete(key);
        void flush();
      }, MARK_READ_DEBOUNCE_MS);
      markReadTimers.set(key, timer);
    },

    markAllSessionsRead: async (serverId) => {
      const state = get();
      const list = state.sessionsByServer[serverId] ?? [];
      const prefix = `${serverId}::`;
      const localUnread = new Set<string>();
      for (const [k, v] of Object.entries(state.unreadBySession)) {
        if (v && k.startsWith(prefix)) localUnread.add(k.slice(prefix.length));
      }
      const unreadTargets = list.filter((s) => !s.archived && isSessionUnread(s, localUnread));
      if (unreadTargets.length === 0) return;
      await Promise.allSettled(
        unreadTargets.map((s) => get().markSessionRead(serverId, s.session_id, { immediate: true }))
      );
    },

    selectServer: async (serverId) => {
      const prevServerId = get().activeServerId;
      if (prevServerId && prevServerId !== serverId) {
        clearDraftPrewarmTimer(prevServerId);
      }
      const cachedProjects = get().projectsByServer[serverId] ?? [];
      const cachedSessions = get().sessionsByServer[serverId] ?? [];
      const nextDraftProject = resolveDefaultDraftProjectId(
        serverId,
        cachedProjects,
        cachedSessions,
        get().lastProjectByServer
      );
      asyncReqSeq.rightPane += 1;
      asyncReqSeq.treePath += 1;
      asyncReqSeq.openFile += 1;
      asyncReqSeq.commitDiff += 1;
      asyncReqSeq.quota += 1;
      asyncReqSeq.ecosystem += 1;
      const nextDraftThreadKey = composerThreadKey(serverId, null);
      set((s) => ({
        activeServerId: serverId,
        selectedProjectFilter: PROJECT_FILTER_ALL,
        parentBreadcrumb: null,
        childInspector: null,
        stagedAttachments: s.stagedAttachmentsBySession[nextDraftThreadKey] ?? [],
        btwCard: s.btwCardBySession[nextDraftThreadKey] ?? null,
        draftProjectId: nextDraftProject,
        draftProjectManuallySelected: false,
        draftModelManuallySelected: false,
        draftMode: null,
        draftAutoApproveAll: false,
        draftSandbox: false,
        draftWorktreePath: null,
        draftAdditionalDirs: [],
        ...EMPTY_RIGHT_PANE_STATE,
      }));
      const defaultCached = pickDefaultVisibleSession(
        serverId,
        cachedSessions,
        get().activityBySession,
        get().childSessionRegistry
      );
      if (defaultCached) {
        await get().selectSession(serverId, defaultCached.session_id);
      } else {
        set({ activeSessionId: null });
      }
      if (!get().demoMode) {
        await get().refreshServer(serverId);
        if (get().activeServerId !== serverId) return;
        const freshSessions = get().sessionsByServer[serverId] ?? [];
        const freshProjects = get().projectsByServer[serverId] ?? [];
        const defaultFresh = pickDefaultVisibleSession(
          serverId,
          freshSessions,
          get().activityBySession,
          get().childSessionRegistry
        );
        if (!get().activeSessionId && defaultFresh) {
          await get().selectSession(serverId, defaultFresh.session_id);
        } else {
          if (!get().activeSessionId) {
            const resolvedDraft = get().draftProjectManuallySelected
              ? get().draftProjectId
              : resolveDefaultDraftProjectId(
                  serverId,
                  freshProjects,
                  freshSessions,
                  get().lastProjectByServer
                );
            if (!get().draftProjectManuallySelected) {
              set({ draftProjectId: resolvedDraft });
            }
            get().scheduleDraftPrewarm(serverId, {
              projectId: resolvedDraft,
              sandbox: get().draftSandbox,
            });
          }
          if (get().rightPaneOpen) {
            await get().refreshRightPane();
          }
        }
      }
    },

    refreshServer: async (serverId) => {
      const before = get();
      if (before.demoMode) return;
      const target = getTarget(before.servers, serverId);
      if (!target) return;
      let epochGeneration = getServerEpochGeneration(serverId);
      const refreshIdentity = {};
      serverRefreshLoads.set(serverId, refreshIdentity);
      const isCurrentRefresh = () => {
        const currentTarget = getTarget(get().servers, serverId);
        return (
          serverRefreshLoads.get(serverId) === refreshIdentity &&
          serverEpochGenerationByServer.get(serverId) === epochGeneration &&
          currentTarget?.baseUrl === target.baseUrl && currentTarget?.token === target.token
        );
      };

      try {
        // Fetch info, sessions, and permissions first so bridge ACP session/list auto-discovery
        // finishes registering newly discovered Antigravity workspaces before listProjects runs.
        const [infoRes, sessionsRes, permsRes] = await Promise.allSettled([
          bridgeClient.getInfo(target),
          bridgeClient.listSessions(target),
          bridgeClient.listPendingPermissions(target),
        ]);
        // Ignore requests superseded by another refresh, epoch change, or target replacement.
        if (!isCurrentRefresh()) return;
        if (infoRes.status === 'rejected') {
          throw infoRes.reason;
        }
        const { info, latencyMs } = infoRes.value;
        const fetchedSessions = sessionsRes.status === 'fulfilled' ? sessionsRes.value : null;
        const fetchedPerms = permsRes.status === 'fulfilled' ? permsRes.value : null;
        const projectsRes = await bridgeClient.listProjects(target).then(
          (value) => ({ ok: true as const, value }),
          () => ({ ok: false as const })
        );
        if (!isCurrentRefresh()) return;
        const proxyStatus =
          info.proxy ??
          (await bridgeClient
            .getSystemProxy(target)
            .catch(() => get().servers.find((srv) => srv.id === serverId)?.proxyStatus ?? null));
        if (!isCurrentRefresh()) return;

        const epochReset = reconcileServerEpochAndSeq(serverId, info.db_epoch, info.latest_seq);
        // An accepted response may itself reset the epoch and invalidate earlier requests.
        epochGeneration = getServerEpochGeneration(serverId);

        if (info.agy_ready === false) {
          scheduleAgyReadyPoll(serverId);
        } else {
          clearAgyReadyPoll(serverId);
        }

        const beforeSrv = before.servers.find((srv) => srv.id === serverId);
        if (
          beforeSrv &&
          (beforeSrv.connectionState !== 'connected' ||
            beforeSrv.baseUrl !== target.baseUrl ||
            (beforeSrv.info?.bridge_version &&
              info.bridge_version &&
              beforeSrv.info.bridge_version !== info.bridge_version))
        ) {
          prewarmUnsupportedServers.delete(serverId);
          fileIndexUnsupportedServers.delete(serverId);
          clearServerFileIndexCache(serverId);
          set((s) => ({
            unsupportedCapabilitiesByServer: omitServerCapability(
              s.unsupportedCapabilitiesByServer,
              serverId
            ),
          }));
        }

        set((s) => {
          if (!s.servers.some((srv) => srv.id === serverId)) return {};
          const cachedProjects = s.projectsByServer[serverId] ?? [];
          const projects = projectsRes.ok ? projectsRes.value : cachedProjects;
          const cachedSessions = s.sessionsByServer[serverId] ?? [];
          const reconciled = fetchedSessions
            ? reconcileSessionRefresh(serverId, fetchedSessions, before, s)
            : { sessions: cachedSessions, metrics: s.metricsBySession };
          const sessions = reconciled.sessions;
          const metrics = reconciled.metrics;
          const shouldResolveDraft =
            s.activeServerId === serverId &&
            !s.activeSessionId &&
            !s.draftProjectManuallySelected;
          const shouldSyncRecentConfig =
            !(s.activeServerId === serverId && !s.activeSessionId && s.draftModelManuallySelected) &&
            Boolean(info.recent_config?.model || info.recent_config?.thinking_level);
          const nextLastModelConfig = shouldSyncRecentConfig
            ? persistLastModelConfig(
                serverId,
                {
                  model: info.recent_config?.model,
                  thinking_level: info.recent_config?.thinking_level,
                },
                s.lastModelConfigByServer
              )
            : s.lastModelConfigByServer;
          const nextConfigTemplates = info.config_template
            ? persistConfigTemplate(serverId, info.config_template, s.configTemplateByServer)
            : s.configTemplateByServer;
          const nextCommandsTemplates = info.available_commands
            ? persistCommandsTemplate(
                serverId,
                info.available_commands,
                s.commandsTemplateByServer
              )
            : s.commandsTemplateByServer;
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
                    error: null,
                  }
                : srv
            ),
            ...(projectsRes.ok || !(serverId in s.projectsByServer)
              ? { projectsByServer: { ...s.projectsByServer, [serverId]: projects } }
              : {}),
            ...(fetchedSessions !== null || !(serverId in s.sessionsByServer)
              ? { sessionsByServer: { ...s.sessionsByServer, [serverId]: sessions } }
              : {}),
            metricsBySession: metrics,
            ...(epochReset
              ? { chatItemsBySession: omitServerKeyPrefix(s.chatItemsBySession, serverId) }
              : {}),
            ...(nextLastModelConfig !== s.lastModelConfigByServer
              ? { lastModelConfigByServer: nextLastModelConfig }
              : {}),
            ...(nextConfigTemplates !== s.configTemplateByServer
              ? { configTemplateByServer: nextConfigTemplates }
              : {}),
            ...(nextCommandsTemplates !== s.commandsTemplateByServer
              ? { commandsTemplateByServer: nextCommandsTemplates }
              : {}),
            ...(fetchedPerms !== null
              ? {
                  pendingPermissions: [
                    ...s.pendingPermissions.filter((p) => p.server_id !== serverId),
                    ...fetchedPerms,
                  ],
                }
              : {}),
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

        const postRefresh = get();
        if (!postRefresh.servers.some((srv) => srv.id === serverId)) return;
        syncTrayFromState(postRefresh);

        if (epochReset && postRefresh.activeServerId === serverId && postRefresh.activeSessionId) {
          void postRefresh.reloadSessionEvents(serverId, postRefresh.activeSessionId);
        }

        // Connect WebSocket for live events (always direct, bypassing system proxy);
        // reuse an already-open socket matching the same base URL & token unless db_epoch reset.
        if (!initialStreamSeqByServer.has(serverId)) {
          initialStreamSeqByServer.set(serverId, info.latest_seq || 0);
        }
        await connectServerWs(
          serverId,
          target,
          getServerLastAckedSeq(serverId) || initialStreamSeqByServer.get(serverId),
          { force: epochReset }
        );
      } catch (err) {
        if (!isCurrentRefresh()) return;
        wsConnectedByServer.delete(serverId);
        clearAgyReadyPoll(serverId);
        const message = (err as Error).message;
        const status = (err as { status?: number }).status;
        const code = (err as { code?: string }).code;
        const isAuth =
          status === 401 ||
          code === 'UNAUTHORIZED' ||
          message.includes('UNAUTHORIZED') ||
          message.includes('401');
        set((s) => {
          if (!s.servers.some((srv) => srv.id === serverId)) return {};
          return {
            servers: s.servers.map((srv) =>
              srv.id === serverId
                ? {
                    ...srv,
                    connectionState: isAuth ? 'auth_error' : 'unreachable',
                    error: message,
                  }
                : srv
            ),
          };
        });
        if (!isAuth) {
          scheduleReconnect(serverId, get);
        }
      } finally {
        if (serverRefreshLoads.get(serverId) === refreshIdentity) serverRefreshLoads.delete(serverId);
      }
    },

    syncServerProjectsAndSessions: async (serverId, opts) => {
      const before = get();
      if (before.demoMode) return;
      const target = getTarget(before.servers, serverId);
      if (!target) return;
      const epochGeneration = getServerEpochGeneration(serverId);
      const isCurrentSync = () => {
        const currentTarget = getTarget(get().servers, serverId);
        return (
          serverEpochGenerationByServer.get(serverId) === epochGeneration &&
          currentTarget?.baseUrl === target.baseUrl && currentTarget?.token === target.token
        );
      };
      try {
        const fetchedSessions = await bridgeClient.listSessions(
          target,
          opts?.forceSync ? { sync: true } : undefined
        );
        if (!isCurrentSync()) return;
        const projects = await bridgeClient.listProjects(target).catch(
          () => get().projectsByServer[serverId] ?? []
        );
        if (!isCurrentSync()) return;
        set((s) => {
          const { sessions, metrics } = reconcileSessionRefresh(serverId, fetchedSessions, before, s);
          const shouldResolveDraft =
            s.activeServerId === serverId &&
            !s.activeSessionId &&
            !s.draftProjectManuallySelected;
          return {
            sessionsByServer: { ...s.sessionsByServer, [serverId]: sessions },
            projectsByServer: { ...s.projectsByServer, [serverId]: projects },
            metricsBySession: metrics,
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
        get().pushToast({ kind: 'success', title: `已连接到 ${input.name}` });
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
      prewarmUnsupportedServers.delete(saved.id);
      fileIndexUnsupportedServers.delete(saved.id);
      clearServerFileIndexCache(saved.id);
      set((s) => ({
        unsupportedCapabilitiesByServer: omitServerCapability(
          s.unsupportedCapabilitiesByServer,
          saved.id
        ),
      }));
      await get().refreshServer(saved.id);
      get().pushToast({ kind: 'success', title: `已添加 ${saved.name}` });
    },

    removeRemoteServer: async (serverId) => {
      if (serverId === 'local') return;
      cancelReconnect(serverId);
      clearDraftPrewarmTimer(serverId);
      clearAgyReadyPoll(serverId);
      prewarmUnsupportedServers.delete(serverId);
      fileIndexUnsupportedServers.delete(serverId);
      clearServerFileIndexCache(serverId);
      clearServerModuleCaches(serverId);
      const prefix = `${serverId}::`;
      for (const k of Array.from(drainTimersByKey.keys())) {
        if (k.startsWith(prefix)) clearQueueDrainTimer(k);
      }
      for (const k of Array.from(drainAttemptsByKey.keys())) {
        if (k.startsWith(prefix)) drainAttemptsByKey.delete(k);
      }
      initialStreamSeqByServer.delete(serverId);
      snapshotSeqByServer.delete(serverId);
      lastAckedSeqByServer.delete(serverId);
      resetServerDbEpoch(serverId);
      wsPendingConnByServer.delete(serverId);
      wsConnectedByServer.delete(serverId);
      localTokenRefreshAttempted.delete(serverId);
      localTokenRefreshInFlight.delete(serverId);
      lastDraftSendSessionByServer.delete(serverId);
      legacySessionRefreshes.delete(serverId);
      if (!get().demoMode) {
        await tauri.bridgeWsDisconnect(serverId).catch(() => {});
        await tauri.deleteRemoteServer(serverId);
      }
      let nextLocalSessionId: string | null = null;
      const wasActive = get().activeServerId === serverId;
      set((s) => {
        const prevStaged = s.stagedAttachmentsBySession;
        for (const [k, list] of Object.entries(prevStaged)) {
          if (k.startsWith(prefix)) revokeAttachmentUrls(list);
        }
        if (s.activeServerId === serverId) {
          const activeKey = composerThreadKey(s.activeServerId, s.activeSessionId);
          if (!(activeKey in prevStaged)) revokeAttachmentUrls(s.stagedAttachments);
        }
        clearComposerDraft(composerThreadKey(serverId, null));
        for (const sess of s.sessionsByServer[serverId] ?? []) {
          clearComposerDraft(sessionKey(serverId, sess.session_id));
        }
        const nextStagedMap = omitServerKeyPrefix(prevStaged, serverId);
        const nextBtwMap = omitServerKeyPrefix(s.btwCardBySession, serverId);
        const nextLocalQueues = omitServerKeyPrefix(s.localQueuedPromptsBySession, serverId);
        if (nextLocalQueues !== s.localQueuedPromptsBySession) {
          savePersistedQueues(nextLocalQueues);
        }
        const nextTemplates = pruneConfigTemplate(serverId, s.configTemplateByServer);
        const nextCommandsTemplates = pruneCommandsTemplate(
          serverId,
          s.commandsTemplateByServer
        );
        const switchedToLocal = s.activeServerId === serverId;
        const nextActivity = omitServerKeyPrefix(s.activityBySession, serverId);
        const localSessions = s.sessionsByServer['local'] ?? [];
        const localProjects = s.projectsByServer['local'] ?? [];
        if (switchedToLocal) {
          nextLocalSessionId =
            pickDefaultVisibleSession('local', localSessions, nextActivity, s.childSessionRegistry)
              ?.session_id ?? null;
        }
        const localDraftKey = composerThreadKey('local', null);
        return {
          servers: s.servers.filter((x) => x.id !== serverId),
          projectsByServer: omitServerKey(s.projectsByServer, serverId),
          sessionsByServer: omitServerKey(s.sessionsByServer, serverId),
          globalAutoApproveByServer: omitServerKey(s.globalAutoApproveByServer, serverId),
          unsupportedCapabilitiesByServer: omitServerCapability(
            s.unsupportedCapabilitiesByServer,
            serverId
          ),
          chatItemsBySession: omitServerKeyPrefix(s.chatItemsBySession, serverId),
          configBySession: omitServerKeyPrefix(s.configBySession, serverId),
          commandsBySession: omitServerKeyPrefix(s.commandsBySession, serverId),
          contextUsageBySession: omitServerKeyPrefix(s.contextUsageBySession, serverId),
          metricsBySession: omitServerKeyPrefix(s.metricsBySession, serverId),
          activityBySession: nextActivity,
          queuedPromptsBySession: omitServerKeyPrefix(s.queuedPromptsBySession, serverId),
          localQueuedPromptsBySession: nextLocalQueues,
          parkedQueueBySession: omitServerKeyPrefix(s.parkedQueueBySession, serverId),
          securityWarningBySession: omitServerKeyPrefix(s.securityWarningBySession, serverId),
          unreadBySession: omitServerKeyPrefix(s.unreadBySession, serverId),
          checkpointsBySession: omitServerKeyPrefix(s.checkpointsBySession, serverId),
          parkedBySession: omitServerKeyPrefix(s.parkedBySession, serverId),
          branchesBySession: omitServerKeyPrefix(s.branchesBySession, serverId),
          worktreesByProject: omitServerKeyPrefix(s.worktreesByProject, serverId),
          gitBranchesByProject: omitServerKeyPrefix(s.gitBranchesByProject, serverId),
          stagedAttachmentsBySession: nextStagedMap,
          btwCardBySession: nextBtwMap,
          pendingPermissions: s.pendingPermissions.filter((p) => p.server_id !== serverId),
          ...(nextTemplates !== s.configTemplateByServer
            ? { configTemplateByServer: nextTemplates }
            : {}),
          ...(nextCommandsTemplates !== s.commandsTemplateByServer
            ? { commandsTemplateByServer: nextCommandsTemplates }
            : {}),
          ...(switchedToLocal
            ? {
                activeServerId: 'local',
                activeSessionId: null,
                selectedProjectFilter: PROJECT_FILTER_ALL,
                parentBreadcrumb: null,
                childInspector: null,
                stagedAttachments: nextStagedMap[localDraftKey] ?? [],
                btwCard: nextBtwMap[localDraftKey] ?? null,
                draftProjectId: resolveDefaultDraftProjectId(
                  'local',
                  localProjects,
                  localSessions,
                  s.lastProjectByServer
                ),
                draftProjectManuallySelected: false,
                draftWorktreePath: null,
                ...EMPTY_RIGHT_PANE_STATE,
              }
            : {}),
        };
      });
      if (wasActive && nextLocalSessionId) {
        void get().selectSession('local', nextLocalSessionId);
      }
      get().pushToast({ kind: 'info', title: '已移除远程节点' });
    },

    restartLocalBridge: async () => {
      if (get().demoMode) {
        get().pushToast({ kind: 'success', title: '本地服务已重启' });
        return;
      }
      clearDraftPrewarmTimer('local');
      wsConnectedByServer.delete('local');
      localTokenRefreshAttempted.delete('local');
      prewarmUnsupportedServers.delete('local');
      fileIndexUnsupportedServers.delete('local');
      clearServerFileIndexCache('local');
      set((s) => ({
        unsupportedCapabilitiesByServer: omitServerCapability(
          s.unsupportedCapabilitiesByServer,
          'local'
        ),
      }));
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
      get().pushToast({ kind: 'success', title: '本地 agy-bridge 已重启' });
    },

    rotateLocalToken: async () => {
      const info = await tauri.rotateLocalBridgeToken();
      wsConnectedByServer.delete('local');
      localTokenRefreshAttempted.delete('local');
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
        title: '配对令牌已轮换',
        detail: '请扫描刷新后的 QR 二维码重新连接移动设备。',
      });
    },

    setProjectFilter: (filter) => {
      const normalizedFilter = filter === '__cli__' ? PROJECT_FILTER_NONE : filter;
      const prev = get();
      const syncDraft =
        !prev.activeSessionId && normalizedFilter !== PROJECT_FILTER_ALL;
      const nextDraftProject =
        normalizedFilter === PROJECT_FILTER_NONE ? PROJECT_FILTER_NONE : normalizedFilter;
      set({
        selectedProjectFilter: normalizedFilter,
        ...(syncDraft
          ? {
              draftProjectId: nextDraftProject,
              draftProjectManuallySelected: true,
              ...(nextDraftProject !== prev.draftProjectId ? { draftWorktreePath: null } : {}),
            }
          : {}),
        ...(get().demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
              selectedFileHighlight: null,
            }),
      });
      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
      if (syncDraft) {
        get().scheduleDraftPrewarm(get().activeServerId, {
          projectId: normalizedFilter,
          sandbox: get().draftSandbox,
        });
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
          title: '路径已拦截（agy ToS）',
          detail: '严禁访问 .gemini 目录。',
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
        get().pushToast({ kind: 'success', title: `已打开 ${cleanName}` });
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
        get().pushToast({ kind: 'success', title: `已添加工作区「${proj.name}」` });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '打开工作区失败',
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
      get().pushToast({ kind: 'info', title: '已从列表移除工作区（本地文件不受影响）' });
    },

    scheduleDraftPrewarm: (serverId, opts) => {
      const state = get();
      if (state.demoMode) return;
      const targetServerId = serverId ?? state.activeServerId;
      if (!targetServerId) return;
      clearDraftPrewarmTimer(targetServerId);
      if (prewarmUnsupportedServers.has(targetServerId)) return;
      const srv = state.servers.find((s) => s.id === targetServerId);
      if (!srv || !srv.baseUrl || srv.connectionState !== 'connected') return;
      if (srv.info?.auth_status === 'unauthenticated') return;

      const projectId = normalizeProjectTarget(
        opts?.projectId !== undefined ? opts.projectId : state.draftProjectId
      );
      const sandbox = opts?.sandbox !== undefined ? Boolean(opts.sandbox) : state.draftSandbox;

      const timer = setTimeout(() => {
        draftPrewarmTimers.delete(targetServerId);
        const latest = get();
        if (latest.demoMode || prewarmUnsupportedServers.has(targetServerId)) return;
        const latestSrv = latest.servers.find((s) => s.id === targetServerId);
        if (!latestSrv || !latestSrv.baseUrl || latestSrv.connectionState !== 'connected') return;
        if (latestSrv.info?.auth_status === 'unauthenticated') return;
        const target = getTarget(latest.servers, targetServerId);
        if (!target) return;
        void bridgeClient
          .prewarmSession(target, projectId, sandbox)
          .then((res) => {
            if (res?.unsupported) {
              prewarmUnsupportedServers.add(targetServerId);
              return;
            }
            if (res?.available_commands && res.available_commands.length > 0) {
              set((s) => {
                if (s.demoMode || !s.servers.some((srv) => srv.id === targetServerId)) {
                  return {};
                }
                const next = persistCommandsTemplate(
                  targetServerId,
                  res.available_commands,
                  s.commandsTemplateByServer
                );
                return next !== s.commandsTemplateByServer
                  ? { commandsTemplateByServer: next }
                  : {};
              });
            }
          })
          .catch(() => {
            // Silent best-effort prewarm hint; never show toasts or error banners.
          });
      }, DRAFT_PREWARM_DEBOUNCE_MS);
      draftPrewarmTimers.set(targetServerId, timer);
    },

    cancelDraftPrewarm: (serverId) => {
      clearDraftPrewarmTimer(serverId);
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

      const draftThreadKey = composerThreadKey(serverId, null);
      set((s) => ({
        activeSessionId: null,
        parentBreadcrumb: null,
        activeModal: null,
        stagedAttachments: s.stagedAttachmentsBySession[draftThreadKey] ?? [],
        btwCard: s.btwCardBySession[draftThreadKey] ?? null,
        draftProjectId: nextDraftProject,
        draftProjectManuallySelected: opts?.projectId !== undefined,
        draftModelManuallySelected: false,
        draftMode: null,
        draftAutoApproveAll: false,
        draftSandbox: false,
        draftWorktreePath: opts?.worktreePath?.trim() ? opts.worktreePath.trim() : null,
        draftAdditionalDirs: [],
        composerFocusNonce: opts?.focusComposer === false ? s.composerFocusNonce : s.composerFocusNonce + 1,
        ...(s.demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
              selectedFileHighlight: null,
            }),
      }));

      get().scheduleDraftPrewarm(serverId, { projectId: nextDraftProject, sandbox: false });

      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
    },

    setDraftProjectId: (projectId) => {
      const nextVal = toDraftProjectValue(projectId);
      set((s) => ({
        draftProjectId: nextVal,
        draftProjectManuallySelected: true,
        ...(nextVal !== s.draftProjectId ? { draftWorktreePath: null } : {}),
        ...(s.demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
              selectedFileHighlight: null,
            }),
      }));
      if (!get().activeSessionId) {
        get().scheduleDraftPrewarm(get().activeServerId, {
          projectId: nextVal,
          sandbox: get().draftSandbox,
        });
      }
      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
    },

    setDraftModelConfig: (patch) => {
      const serverId = get().activeServerId;
      const nextMap = persistLastModelConfig(serverId, patch);
      set({
        lastModelConfigByServer: nextMap,
        draftModelManuallySelected: true,
      });
    },

    setDraftMode: (mode, autoApproveAll) => {
      const normalized = mode?.trim() ? mode.trim() : null;
      const resolvedBypass =
        autoApproveAll !== undefined
          ? Boolean(autoApproveAll)
          : normalized === 'bypass' || normalized === 'auto_approve_all';
      set({
        draftMode: normalized,
        draftAutoApproveAll: resolvedBypass,
      });
    },

    setDraftSandbox: (sandbox) => {
      set({ draftSandbox: sandbox });
      if (!get().activeSessionId) {
        get().scheduleDraftPrewarm(get().activeServerId, {
          projectId: get().draftProjectId,
          sandbox,
        });
      }
    },

    setDraftWorktreePath: (path) => {
      const clean = path?.trim() ? path.trim() : null;
      if (clean && isForbiddenGeminiPath(clean)) {
        get().pushToast({
          kind: 'error',
          title: '路径已拦截（agy ToS）',
          detail: 'Worktree 路径不能包含 .gemini。',
        });
        return;
      }
      set({ draftWorktreePath: clean });
    },

    addDraftAdditionalDir: (dirPath) => {
      const clean = dirPath.trim();
      if (!clean) return false;
      if (isForbiddenGeminiPath(clean)) {
        get().pushToast({
          kind: 'error',
          title: '路径已拦截（agy ToS）',
          detail: '附加目录不能包含 .gemini。',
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

    openChildInspector: async (serverId, parentSessionId, childSessionId, opts) => {
      const childId = childSessionId.trim();
      if (!childId || childId === parentSessionId) return;
      const key = sessionKey(serverId, childId);
      const nextRegistry = registerChildSession(get().childSessionRegistry, serverId, childId, parentSessionId);
      if (nextRegistry !== get().childSessionRegistry) saveChildSessionRegistry(nextRegistry);
      set({
        childSessionRegistry: nextRegistry,
        childInspector: {
          serverId,
          parentSessionId,
          sessionId: childId,
          title: opts?.title || `Worker ${childId.slice(0, 8)}`,
          role: opts?.role,
          loading: !get().chatItemsBySession[key],
          error: null,
        },
        rightPaneOpen: true,
        rightPaneTab: 'swarm',
      });

      const isCurrent = () => {
        const ci = get().childInspector;
        return Boolean(ci && ci.serverId === serverId && ci.sessionId === childId);
      };
      const patchInspector = (patch: Partial<ChildInspectorState>) => {
        if (!isCurrent()) return;
        set((s) => (s.childInspector ? { childInspector: { ...s.childInspector, ...patch } } : {}));
      };

      if (get().demoMode) {
        if (!get().chatItemsBySession[key]) {
          const now = new Date().toISOString();
          set((s) => ({
            chatItemsBySession: {
              ...s.chatItemsBySession,
              [key]: [
                {
                  kind: 'system_notice',
                  id: `sys_child_${childId}`,
                  seq: 1,
                  timestamp: now,
                  message: `Inspecting worker thread ${opts?.title || childId}`,
                },
                {
                  kind: 'agent_message',
                  id: `asst_child_${childId}`,
                  seq: 2,
                  timestamp: now,
                  text: `**${opts?.title || 'Worker'}** is working on its assigned slice. Its transcript stays in the Swarm panel so the parent thread keeps focus.`,
                  isStreaming: false,
                },
              ],
            },
          }));
        }
        patchInspector({ loading: false, error: null });
        return;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) {
        patchInspector({ loading: false, error: 'Server is not connected.' });
        return;
      }
      const historyLoad = beginSessionHistoryLoad(key);
      try {
        // Same authorization path as the legacy drill-in, but we never switch the active
        // session nor upsert the child into the visible thread list.
        const activated = await bridgeClient.activateSession(target, childId, {
          parentSessionId,
          title: opts?.title,
          role: opts?.role,
        });
        if (sessionHistoryLoads.get(key) !== historyLoad) return;
        const history = await getSessionHistory(target, childId);
        if (sessionHistoryLoads.get(key) !== historyLoad) return;
        const acc = getOrCreateAccumulator(key, activated.config);
        acc.replaceHistory(history, activated.config, historyLoad.liveAfterSeq);
        const accStatus = acc.latestSessionStatus;
        const status = accStatus?.status ?? activated.session?.status ?? 'idle';
        const isIdle = status === 'idle' || status === 'error' || Boolean(accStatus?.parkedWaitingSubagents);
        const snap = acc.snapshot([], isIdle);
        set((s) => ({
          chatItemsBySession: { ...s.chatItemsBySession, [key]: snap.items },
          configBySession: { ...s.configBySession, [key]: snap.latestConfig ?? activated.config },
        }));
        patchInspector({ loading: false, error: null });
      } catch (err) {
        patchInspector({
          loading: false,
          error: err instanceof Error ? err.message : String(err),
        });
      }
    },

    refreshChildInspector: async () => {
      const ci = get().childInspector;
      if (!ci) return;
      set((s) => (s.childInspector ? { childInspector: { ...s.childInspector, loading: true, error: null } } : {}));
      await get().openChildInspector(ci.serverId, ci.parentSessionId, ci.sessionId, {
        title: ci.title,
        role: ci.role,
      });
    },

    closeChildInspector: () => set({ childInspector: null }),

    selectSession: async (serverId, sessionId, opts) => {
      clearDraftPrewarmTimer(get().activeServerId);
      clearDraftPrewarmTimer(serverId);
      const key = sessionKey(serverId, sessionId);
      const nextThreadKey = composerThreadKey(serverId, sessionId);
      const existingSess = (get().sessionsByServer[serverId] ?? []).find(
        (s) => s.session_id === sessionId
      );
      const shouldSyncRead = Boolean(
        get().unreadBySession[key] ||
          (existingSess &&
            (isSessionUnread(existingSess) ||
              (typeof existingSess.latest_seq === 'number' &&
                typeof existingSess.last_read_seq === 'number' &&
                existingSess.latest_seq > existingSess.last_read_seq)))
      );
      const nextLastFromCache =
        !opts?.asChildOf && existingSess
          ? persistLastProject(serverId, existingSess.project_id)
          : get().lastProjectByServer;
      set((s) => {
        const nextUnread = s.unreadBySession[key] ? { ...s.unreadBySession } : s.unreadBySession;
        if (nextUnread !== s.unreadBySession) delete nextUnread[key];
        const nextDraftProj =
          !opts?.asChildOf && existingSess ? toDraftProjectValue(existingSess.project_id) : undefined;
        return {
          activeServerId: serverId,
          activeSessionId: sessionId,
          parentBreadcrumb: opts?.asChildOf ?? null,
          stagedAttachments: s.stagedAttachmentsBySession[nextThreadKey] ?? [],
          btwCard: s.btwCardBySession[nextThreadKey] ?? null,
          lastProjectByServer: nextLastFromCache,
          unreadBySession: nextUnread,
          ...(nextDraftProj !== undefined
            ? {
                draftProjectId: nextDraftProj,
                draftProjectManuallySelected: false,
                ...(nextDraftProj !== s.draftProjectId ? { draftWorktreePath: null } : {}),
              }
            : {}),
        };
      });
      if (shouldSyncRead) {
        void get().markSessionRead(serverId, sessionId);
      }

      if (get().demoMode) {
        const existsInList = Boolean(existingSess);
        if (!existsInList && opts?.asChildOf) {
          const now = new Date().toISOString();
          const workerSess: SessionSummary = {
            session_id: sessionId,
            project_id: '',
            cwd: 'C:\\Users\\dev\\workspace\\agy-mobile',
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
          const demo = await loadDemoFixtures();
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
            configBySession: { ...s.configBySession, [key]: demo.DEMO_CONFIG_OPTIONS },
            commandsBySession: { ...s.commandsBySession, [key]: demo.DEMO_SLASH_COMMANDS },
          }));
        }
        void get().refreshSessionBranches(serverId, sessionId);
        return;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) return;

      const historyLoad = beginSessionHistoryLoad(key);
      try {
        // Activate FIRST so newly-drilled child sessions are authorized/created and ACP
        // `session/load` finishes replaying events into SQLite before GET /events runs.
        const activated = await bridgeClient.activateSession(target, sessionId, {
          parentSessionId: opts?.asChildOf?.sessionId,
          title: opts?.title,
          role: opts?.role,
        });
        if (sessionHistoryLoads.get(key) !== historyLoad) return;
        const [history, actRes, cmds] = await Promise.all([
          getSessionHistory(target, sessionId),
          bridgeClient.getSessionActivity(target, sessionId).catch(() => ({
            activity: null,
            queued_prompts: [],
          })),
          bridgeClient.getSessionCommands(target, sessionId).catch(() => []),
        ]);
        if (sessionHistoryLoads.get(key) !== historyLoad) return;

        const acc = getOrCreateAccumulator(key, activated.config);
        acc.replaceHistory(history, activated.config, historyLoad.liveAfterSeq);
        const sess =
          activated.session ??
          (get().sessionsByServer[serverId] ?? []).find((s) => s.session_id === sessionId);
        const accStatus = acc.latestSessionStatus;
        const isParked = Boolean(
          sess?.parked_waiting_subagents || accStatus?.parkedWaitingSubagents
        );
        const rawEffectiveStatus = accStatus?.status ?? sess?.status ?? 'idle';
        const hasPendingPerm = get().pendingPermissions.some(
          (p) => p.server_id === serverId && p.session_id === sessionId
        );
        const effectiveStatus =
          hasPendingPerm && rawEffectiveStatus === 'running'
            ? 'waiting_permission'
            : rawEffectiveStatus;
        const isIdle =
          effectiveStatus === 'idle' || effectiveStatus === 'error' || isParked;
        const existingOpts = optimisticBySession.get(key) ?? [];
        const remainingOpts = existingOpts.filter((o) => !acc.isConfirmedByServer(o));
        if (remainingOpts.length > 0) {
          optimisticBySession.set(key, remainingOpts);
        } else {
          optimisticBySession.delete(key);
        }
        const snap = acc.snapshot(remainingOpts, isIdle);

        const resolvedCmds =
          activated.available_commands.length > 0
            ? activated.available_commands
            : snap.latestCommands && snap.latestCommands.length > 0
              ? snap.latestCommands
              : cmds;

        const normalizedSess = sess
          ? {
              ...sess,
              status: isParked ? ('idle' as const) : effectiveStatus,
              parked_waiting_subagents: isParked,
            }
          : null;

        const resolvedConfig = snap.latestConfig ?? activated.config;
        set((s) => {
          const isStillActive = s.activeServerId === serverId && s.activeSessionId === sessionId;
          const nextLast =
            isStillActive && !opts?.asChildOf && sess
              ? persistLastProject(serverId, sess.project_id)
              : s.lastProjectByServer;
          const nextDraftProj =
            isStillActive && !opts?.asChildOf && normalizedSess
              ? toDraftProjectValue(normalizedSess.project_id)
              : undefined;
          const nextTemplates = persistConfigTemplate(serverId, resolvedConfig, s.configTemplateByServer);
          const nextCommandsTemplates = persistCommandsTemplate(
            serverId,
            resolvedCmds,
            s.commandsTemplateByServer
          );
          return {
          ...(isStillActive ? { lastProjectByServer: nextLast, draftModelManuallySelected: false } : {}),
          ...(nextDraftProj !== undefined
            ? {
                draftProjectId: nextDraftProj,
                draftProjectManuallySelected: false,
                ...(nextDraftProj !== s.draftProjectId ? { draftWorktreePath: null } : {}),
              }
            : {}),
          sessionsByServer: normalizedSess
            ? {
                ...s.sessionsByServer,
                [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], normalizedSess),
              }
            : s.sessionsByServer,
          parkedBySession: {
            ...s.parkedBySession,
            [key]: isParked,
          },
          chatItemsBySession: { ...s.chatItemsBySession, [key]: snap.items },
          configBySession: {
            ...s.configBySession,
            [key]: resolvedConfig,
          },
          ...(nextTemplates !== s.configTemplateByServer
            ? { configTemplateByServer: nextTemplates }
            : {}),
          ...(nextCommandsTemplates !== s.commandsTemplateByServer
            ? { commandsTemplateByServer: nextCommandsTemplates }
            : {}),
          commandsBySession: {
            ...s.commandsBySession,
            [key]: resolvedCmds,
          },
          contextUsageBySession: updateSessionValue(
            s.contextUsageBySession, key,
            snap.latestContextUsage ?? (acc.hasRewindUsage ? null : normalizedSess?.context_usage ?? undefined)
          ),
          metricsBySession: updateSessionValue(
            s.metricsBySession, key,
            snap.latestSessionMetrics ?? (acc.hasRewindMetrics ? null : normalizedSess?.metrics ?? undefined)
          ),
          activityBySession:
            actRes.activity ?? snap.latestAgentActivity ?? normalizedSess?.agent_activity
              ? {
                  ...s.activityBySession,
                  [key]: (actRes.activity ?? snap.latestAgentActivity ?? normalizedSess?.agent_activity)!,
                }
              : s.activityBySession,
          queuedPromptsBySession: {
            ...s.queuedPromptsBySession,
            [key]: actRes.queued_prompts,
          },
          };
        });

        void get().refreshSessionBranches(serverId, sessionId);

        if (get().rightPaneOpen && get().activeServerId === serverId && get().activeSessionId === sessionId) {
          await get().refreshRightPane();
        }
      } catch (err) {
        if (sessionHistoryLoads.get(key) !== historyLoad) return;
        const starting = isAgyStartingError(err);
        get().pushToast({
          kind: starting ? 'info' : 'error',
          title: starting ? '正在连接 agy 运行时…' : '加载对话失败',
          detail: formatBridgeErrorMessage(err),
        });
      } finally {
        if (sessionHistoryLoads.get(key) === historyLoad) sessionHistoryLoads.delete(key);
      }
    },

    returnToParentSession: async () => {
      const parent = get().parentBreadcrumb;
      if (!parent) return;
      await get().selectSession(parent.serverId, parent.sessionId);
    },

    createSession: async (opts) => createSessionInternal(opts),

    fetchSessionItemsForExport: async (serverId, sessionId) => {
      const state = get();
      const key = sessionKey(serverId, sessionId);
      const cached = state.chatItemsBySession[key];
      if (cached && cached.length > 0) return cached;
      if (state.demoMode) return cached ?? [];

      const target = getTarget(state.servers, serverId);
      if (!target) {
        const err = new Error('Bridge server is not connected.');
        get().pushToast({
          kind: 'error',
          title: '导出对话失败',
          detail: err.message,
        });
        throw err;
      }
      try {
        const history = await getSessionHistory(target, sessionId);
        const config = get().configBySession[key] ?? null;
        const acc = new IncrementalChatAccumulator(config);
        acc.replaceHistory(history, config, 0);
        const sess = (get().sessionsByServer[serverId] ?? []).find(
          (s) => s.session_id === sessionId
        );
        const isIdle = sess
          ? sess.status === 'idle' || sess.status === 'error' || Boolean(sess.parked_waiting_subagents)
          : true;
        return acc.snapshot([], isIdle).items;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '导出对话失败',
          detail: (err as Error).message,
        });
        throw err;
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

    patchSessionMeta: async (serverId, sessionId, patch) => {
      const cleanPatch: PatchSessionMetaRequest = {};
      if (patch.title !== undefined) {
        const trimmed = patch.title.trim();
        if (!trimmed || Array.from(trimmed).length > 200) {
          get().pushToast({
            kind: 'warning',
            title: '会话标题无效',
            detail: '标题不能为空且不能超过 200 个字符。',
          });
          return null;
        }
        cleanPatch.title = trimmed;
      }
      if (patch.pinned !== undefined) cleanPatch.pinned = Boolean(patch.pinned);
      if (patch.archived !== undefined) cleanPatch.archived = Boolean(patch.archived);
      if (
        cleanPatch.title === undefined &&
        cleanPatch.pinned === undefined &&
        cleanPatch.archived === undefined
      ) {
        return null;
      }

      const prevList = get().sessionsByServer[serverId] ?? [];
      const prevSess = prevList.find((sess) => sess.session_id === sessionId);
      if (!prevSess) return null;

      const now = new Date().toISOString();
      const optimistic: SessionSummary = {
        ...prevSess,
        ...(cleanPatch.title !== undefined ? { title: cleanPatch.title, updated_at: now } : {}),
        ...(cleanPatch.pinned !== undefined
          ? { pinned: cleanPatch.pinned, pinned_at: cleanPatch.pinned ? prevSess.pinned_at || now : '' }
          : {}),
        ...(cleanPatch.archived !== undefined
          ? {
              archived: cleanPatch.archived,
              archived_at: cleanPatch.archived ? prevSess.archived_at || now : '',
            }
          : {}),
      };

      set((s) => ({
        sessionsByServer: {
          ...s.sessionsByServer,
          [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
            sess.session_id === sessionId ? optimistic : sess
          ),
        },
      }));

      if (get().demoMode) return optimistic;
      const target = getTarget(get().servers, serverId);
      if (!target) {
        set((s) => ({
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
              sess.session_id === sessionId ? prevSess : sess
            ),
          },
        }));
        return null;
      }

      try {
        const updated = await bridgeClient.patchSessionMeta(target, sessionId, cleanPatch);
        const merged = { ...optimistic, ...updated };
        set((s) => ({
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
              sess.session_id === sessionId ? merged : sess
            ),
          },
        }));
        return merged;
      } catch (err) {
        set((s) => ({
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
              sess.session_id === sessionId ? prevSess : sess
            ),
          },
        }));
        get().pushToast({
          kind: 'error',
          title: '更新会话信息失败',
          detail: (err as Error).message,
        });
        return null;
      }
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
      const keysToRemove = new Set([key]);
      let nextActiveToSelect: string | null = null;
      let transitionedToDraft: string | null = null;
      set((s) => {
        const purged = buildPurgedSessionsPatch(s, keysToRemove);
        const remaining = (s.sessionsByServer[serverId] ?? []).filter(
          (sess) => sess.session_id !== sessionId
        );
        const wasActive = s.activeServerId === serverId && s.activeSessionId === sessionId;
        const picked = wasActive
          ? pickDefaultVisibleSession(
              serverId,
              remaining,
              purged.activityBySession ?? s.activityBySession,
              s.childSessionRegistry
            )
          : null;
        const nextActive = wasActive ? (picked?.session_id ?? null) : s.activeSessionId;
        if (wasActive && nextActive) {
          nextActiveToSelect = nextActive;
        }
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
        if (wasActive && nextActive === null) {
          transitionedToDraft = nextDraft;
        }
        const nextThreadKey = composerThreadKey(s.activeServerId, nextActive);
        return {
          ...purged,
          sessionsByServer: { ...s.sessionsByServer, [serverId]: remaining },
          activeSessionId: nextActive,
          draftProjectId: nextDraft,
          ...(wasActive
            ? {
                parentBreadcrumb: null,
                ...(nextDraft !== s.draftProjectId ? { draftWorktreePath: null } : {}),
                stagedAttachments:
                  (purged.stagedAttachmentsBySession ?? s.stagedAttachmentsBySession)[nextThreadKey] ?? [],
                btwCard: (purged.btwCardBySession ?? s.btwCardBySession)[nextThreadKey] ?? null,
              }
            : {}),
          pendingPermissions: s.pendingPermissions.filter(
            (p) => !(p.server_id === serverId && p.session_id === sessionId)
          ),
        };
      });
      if (nextActiveToSelect) {
        void get().selectSession(serverId, nextActiveToSelect);
      } else if (transitionedToDraft !== null) {
        get().scheduleDraftPrewarm(serverId, {
          projectId: transitionedToDraft,
          sandbox: get().draftSandbox,
        });
      }
    },

    patchActiveSessionConfig: async (patch) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);

      const resolvedAutoApprove =
        patch.auto_approve_all !== undefined
          ? patch.auto_approve_all
          : patch.mode === 'bypass' || patch.mode === 'allow-all' || patch.mode === 'auto_approve_all'
            ? true
            : patch.mode !== undefined
              ? false
              : undefined;

      if (demoMode) {
        const demo = await loadDemoFixtures();
        const current = get().configBySession[key] ?? demo.DEMO_CONFIG_OPTIONS;
        const nextConfigs = current.config_options.map((c) => {
          const idLow = (c.id || '').toLowerCase();
          const catLow = (c.category || '').toLowerCase();
          if (
            patch.model &&
            (MODEL_CONFIG_KEYS as readonly string[]).some((k) => k === idLow || k === catLow)
          ) {
            return { ...c, current_value: patch.model };
          }
          if (
            patch.thinking_level &&
            (THINKING_CONFIG_KEYS as readonly string[]).some((k) => k === idLow || k === catLow)
          ) {
            return { ...c, current_value: patch.thinking_level };
          }
          return c;
        });
        const nextSessionConfig: SessionConfigOptions = {
          ...current,
          config_options: nextConfigs,
          current_mode_id: patch.mode ?? current.current_mode_id,
          auto_approve_all:
            resolvedAutoApprove !== undefined ? resolvedAutoApprove : current.auto_approve_all,
        };
        const nextLastModelConfig =
          patch.model || patch.thinking_level
            ? persistLastModelConfig(activeServerId, {
                model: patch.model,
                thinking_level: patch.thinking_level,
              })
            : get().lastModelConfigByServer;
        set((s) => ({
          lastModelConfigByServer: nextLastModelConfig,
          configBySession: {
            ...s.configBySession,
            [key]: nextSessionConfig,
          },
          configTemplateByServer: {
            ...s.configTemplateByServer,
            [activeServerId]: nextSessionConfig,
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
                    auto_approve_all:
                      resolvedAutoApprove !== undefined
                        ? resolvedAutoApprove
                        : sess.auto_approve_all,
                  }
                : sess
            ),
          },
          pendingPermissions:
            resolvedAutoApprove === true
              ? s.pendingPermissions.filter(
                  (p) => !(p.server_id === activeServerId && p.session_id === activeSessionId)
                )
              : s.pendingPermissions,
        }));
        if (resolvedAutoApprove === true) {
          syncTrayFromState(get());
        }
        return;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return;
      try {
        const res = await bridgeClient.patchSessionConfig(target, activeSessionId, patch);
        const finalAutoApprove =
          res.session?.auto_approve_all ?? res.config.auto_approve_all ?? resolvedAutoApprove;
        const persistedModel = patch.model
          ? findModelConfigOption(res.config)?.current_value ||
            res.session?.model ||
            patch.model
          : undefined;
        const persistedThinking = patch.thinking_level
          ? findThinkingConfigOption(res.config)?.current_value ||
            res.session?.thinking_level ||
            patch.thinking_level
          : undefined;
        const nextLastModelConfig =
          persistedModel || persistedThinking
            ? persistLastModelConfig(activeServerId, {
                model: persistedModel,
                thinking_level: persistedThinking,
              })
            : get().lastModelConfigByServer;
        set((s) => {
          const nextTemplates = persistConfigTemplate(
            activeServerId,
            res.config,
            s.configTemplateByServer
          );
          const hasUpdatedCommands = res.available_commands.length > 0;
          const nextCommandsTemplates = hasUpdatedCommands
            ? persistCommandsTemplate(
                activeServerId,
                res.available_commands,
                s.commandsTemplateByServer
              )
            : s.commandsTemplateByServer;
          return {
          lastModelConfigByServer: nextLastModelConfig,
          configBySession: { ...s.configBySession, [key]: res.config },
          ...(nextTemplates !== s.configTemplateByServer
            ? { configTemplateByServer: nextTemplates }
            : {}),
          ...(nextCommandsTemplates !== s.commandsTemplateByServer
            ? { commandsTemplateByServer: nextCommandsTemplates }
            : {}),
          ...(hasUpdatedCommands
            ? {
                commandsBySession: {
                  ...s.commandsBySession,
                  [key]: res.available_commands,
                },
              }
            : {}),
          sessionsByServer: res.session
            ? {
                ...s.sessionsByServer,
                [activeServerId]: upsertSession(s.sessionsByServer[activeServerId] ?? [], {
                  ...res.session,
                  ...(finalAutoApprove !== undefined ? { auto_approve_all: finalAutoApprove } : {}),
                }),
              }
            : finalAutoApprove !== undefined
              ? {
                  ...s.sessionsByServer,
                  [activeServerId]: (s.sessionsByServer[activeServerId] ?? []).map((sess) =>
                    sess.session_id === activeSessionId
                      ? {
                          ...sess,
                          mode: patch.mode ?? sess.mode,
                          auto_approve_all: finalAutoApprove,
                        }
                      : sess
                  ),
                }
              : s.sessionsByServer,
          pendingPermissions:
            finalAutoApprove === true
              ? s.pendingPermissions.filter(
                  (p) => !(p.server_id === activeServerId && p.session_id === activeSessionId)
                )
              : s.pendingPermissions,
          };
        });
        if (finalAutoApprove === true) {
          syncTrayFromState(get());
        }
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '更新对话配置失败',
          detail: (err as Error).message,
        });
      }
    },

    stageFiles: async (files) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (files.length === 0) return;

      const targetThreadKey = composerThreadKey(activeServerId, activeSessionId);
      const isDraftMode = !activeSessionId;
      const canCreateObjectUrl =
        typeof URL !== 'undefined' && typeof URL.createObjectURL === 'function';
      const staged: StagedAttachment[] = files.map((file) => {
        const isImg = isImageFile(file);
        const inferredMime = inferImageMimeFromName(file.name);
        const mimeType =
          file.type || inferredMime || (isImg ? 'image/png' : 'application/octet-stream');
        let previewUrl: string | undefined;
        if (isImg && canCreateObjectUrl) {
          try {
            previewUrl = URL.createObjectURL(file);
          } catch {
            previewUrl = undefined;
          }
        }
        return {
          localId: `att_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
          filename: file.name || (isImg ? 'pasted-image.png' : 'attachment.bin'),
          mimeType,
          sizeBytes: file.size,
          kind: isImg ? 'image' : 'file',
          previewUrl,
          file,
          uploadState: isDraftMode && !demoMode ? 'staged' : 'uploading',
        };
      });

      const updateStagedItem = (
        localId: string,
        updater: (item: StagedAttachment) => StagedAttachment
      ) => {
        set((s) => {
          const current = getStagedListForKey(s, targetThreadKey);
          if (!current.some((a) => a.localId === localId)) return {};
          const next = current.map((a) => (a.localId === localId ? updater(a) : a));
          return withStagedListForKey(s, targetThreadKey, next);
        });
      };

      set((s) => {
        const current = getStagedListForKey(s, targetThreadKey);
        return withStagedListForKey(s, targetThreadKey, [...current, ...staged]);
      });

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
          updateStagedItem(item.localId, (a) => ({ ...a, uploadState: 'uploaded', uploaded }));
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
          updateStagedItem(item.localId, (a) => ({
            ...a,
            uploadState: 'uploaded',
            uploaded: { ...uploaded, local_preview_url: item.previewUrl },
          }));
        } catch (err) {
          updateStagedItem(item.localId, (a) => ({
            ...a,
            uploadState: 'failed',
            error: (err as Error).message,
          }));
        }
      }
    },

    removeStagedAttachment: (localId) =>
      set((s) => {
        const tk = composerThreadKey(s.activeServerId, s.activeSessionId);
        const current = getStagedListForKey(s, tk);
        const target = current.find((a) => a.localId === localId);
        if (target) {
          revokeAttachmentUrls([target]);
        }
        return withStagedListForKey(
          s,
          tk,
          current.filter((a) => a.localId !== localId)
        );
      }),

    sendPrompt: async (rawText, mode = 'auto') => {
      const text = rawText.trim();

      if (isBlockedLogoutPrompt(text)) {
        get().pushToast({
          kind: 'warning',
          title: '不支持在远程对话中执行 /logout',
          detail: '请在本机终端运行 agy acp --login 管理登录状态。',
        });
        return false;
      }

      // Intercept /btw <question> cleanly: never interrupts an active turn or mutates main timeline!
      const btwMatch = /^\/btw(?:\s+([\s\S]*))?$/i.exec(text);
      if (btwMatch) {
        const question = (btwMatch[1] ?? '').trim();
        if (!question) {
          get().pushToast({
            kind: 'info',
            title: '请输入侧边问题',
            detail: '用法：/btw <问题>（不打断主任务、不污染主对话上下文）',
          });
          return false;
        }
        const { demoMode, activeSessionId } = get();
        if (!demoMode && !activeSessionId) {
          await get().askBtw(question);
          return false;
        }
        return get().askBtw(question);
      }

      const initial = get();
      if (initial.isSendingPrompt) return false;
      const { activeServerId, demoMode } = initial;
      const sourceThreadKey = composerThreadKey(activeServerId, initial.activeSessionId);
      const sourceStaged = getStagedListForKey(initial, sourceThreadKey);
      const sendBatch = sourceStaged.filter(
        (a) => a.uploadState === 'uploaded' || a.uploadState === 'staged'
      );
      const sendBatchIds = new Set(sendBatch.map((a) => a.localId));
      const hasAnyAttachment = sendBatch.length > 0;
      if (!text && !hasAnyAttachment) return false;
      clearDraftPrewarmTimer(activeServerId);
      if (!initial.activeSessionId) {
        lastDraftSendSessionByServer.set(activeServerId, null);
      }

      const previewAttachments: AttachmentSummary[] = sendBatch.map(
        (a) =>
          a.uploaded ?? {
            attachment_id: a.localId,
            kind: a.kind,
            filename: a.filename,
            mime_type: a.mimeType,
            size: a.sizeBytes,
            local_preview_url: a.previewUrl,
          }
      );
      const localId = `opt_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`;
      const optimisticTimestamp = new Date().toISOString();
      const shouldShowOptimistic = !demoMode && mode !== 'queue';
      let optMsg: OptimisticUserMessage | null = null;
      let resolvedSessionId = initial.activeSessionId;

      if (!resolvedSessionId) {
        const initialDraftOpt: OptimisticUserMessage | null = shouldShowOptimistic
          ? {
              localId,
              turnId: '',
              text,
              attachments: previewAttachments,
              baselineMaxSeq: 0,
              timestamp: optimisticTimestamp,
            }
          : null;
        if (shouldShowOptimistic) {
          optMsg = initialDraftOpt;
          set({
            isSendingPrompt: true,
            pendingDraftMessage: {
              serverId: activeServerId,
              localId,
              text,
              attachments: previewAttachments,
              timestamp: optimisticTimestamp,
            },
          });
        } else {
          set({ isSendingPrompt: true });
        }
        const draftProject = normalizeProjectTarget(initial.draftProjectId);
        const created = await createSessionInternal(
          {
            projectId: draftProject,
            sandbox: initial.draftSandbox,
            additionalDirs: initial.draftAdditionalDirs,
            ...(initial.draftWorktreePath ? { worktreePath: initial.draftWorktreePath } : {}),
          },
          initialDraftOpt ? { optMsg: initialDraftOpt, pendingDraftLocalId: localId } : undefined,
          sendBatchIds
        );
        if (!created) {
          removeOptimisticMessage(activeServerId, null, localId, localId);
          set({ isSendingPrompt: false });
          return false;
        }
        resolvedSessionId = created.session_id;
        lastDraftSendSessionByServer.set(activeServerId, resolvedSessionId);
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
        if (shouldShowOptimistic) {
          if (!getTarget(get().servers, activeServerId)) {
            set({ isSendingPrompt: false });
            return false;
          }
          const existingKey = sessionKey(activeServerId, resolvedSessionId);
          const existingAcc = getOrCreateAccumulator(
            existingKey,
            get().configBySession[existingKey] ?? null
          );
          optMsg = {
            localId,
            turnId: '',
            text,
            attachments: previewAttachments,
            baselineMaxSeq: existingAcc.currentMaxSeq(),
            timestamp: optimisticTimestamp,
          };
          set((s) => ({
            isSendingPrompt: true,
            localPromptSend: { key: existingKey, nonce: (s.localPromptSend?.nonce ?? 0) + 1 },
          }));
          upsertOptimisticMessage(activeServerId, resolvedSessionId, optMsg);
        }
      }

      const targetThreadKey = composerThreadKey(activeServerId, resolvedSessionId);
      const updateTargetStaged = (
        attLocalId: string,
        updater: (a: StagedAttachment) => StagedAttachment,
        extraPatch?: Partial<AppState>
      ) => {
        set((s) => {
          const current = getStagedListForKey(s, targetThreadKey);
          const next = current.map((a) => (a.localId === attLocalId ? updater(a) : a));
          return {
            ...withStagedListForKey(s, targetThreadKey, next),
            ...(extraPatch ?? {}),
          };
        });
      };
      const consumeSentAttachments = (extraPatch?: Partial<AppState>) => {
        set((s) => {
          const current = getStagedListForKey(s, targetThreadKey);
          const removed = current.filter((a) => sendBatchIds.has(a.localId));
          revokeAttachmentUrls(removed);
          const remaining = current.filter((a) => !sendBatchIds.has(a.localId));
          return {
            ...withStagedListForKey(s, targetThreadKey, remaining),
            ...(extraPatch ?? {}),
          };
        });
      };

      // Upload any deferred draft attachments from this snapshotted batch against the resolved session
      const pendingUploads = sendBatch.filter((a) => a.uploadState === 'staged');
      const uploadedByLocalId = new Map<string, AttachmentSummary>();
      for (const item of sendBatch) {
        if (item.uploadState === 'uploaded' && item.uploaded) {
          uploadedByLocalId.set(item.localId, item.uploaded);
        }
      }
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
            uploadedByLocalId.set(item.localId, uploaded);
            updateTargetStaged(item.localId, (a) => ({ ...a, uploadState: 'uploaded', uploaded }));
            continue;
          }
          const uploadTarget = getTarget(get().servers, activeServerId);
          if (!uploadTarget) {
            if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
            set({ isSendingPrompt: false });
            return false;
          }
          updateTargetStaged(item.localId, (a) => ({
            ...a,
            uploadState: 'uploading',
            error: undefined,
          }));
          try {
            const uploaded = await bridgeClient.uploadAttachment(uploadTarget, resolvedSessionId, {
              file: item.file,
              filename: item.filename,
              mimeType: item.mimeType,
            });
            const enriched = { ...uploaded, local_preview_url: item.previewUrl };
            uploadedByLocalId.set(item.localId, enriched);
            updateTargetStaged(item.localId, (a) => ({
              ...a,
              uploadState: 'uploaded',
              uploaded: enriched,
            }));
          } catch (err) {
            if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
            updateTargetStaged(
              item.localId,
              (a) => ({ ...a, uploadState: 'failed', error: (err as Error).message }),
              { isSendingPrompt: false }
            );
            get().pushToast({
              kind: 'error',
              title: `上传 ${item.filename} 失败`,
              detail: (err as Error).message,
            });
            return false;
          }
        }
      }

      const uploadedAtts = sendBatch
        .map((a) => uploadedByLocalId.get(a.localId))
        .filter((a): a is AttachmentSummary => Boolean(a));
      if (!text && uploadedAtts.length === 0) {
        if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
        set({ isSendingPrompt: false });
        return false;
      }

      const key = sessionKey(activeServerId, resolvedSessionId);
      if (mode !== 'queue' && get().parkedQueueBySession[key]) {
        set((s) => ({ parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false } }));
      }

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
          set((s) => {
            const current = getStagedListForKey(s, targetThreadKey);
            revokeAttachmentUrls(current.filter((a) => sendBatchIds.has(a.localId)));
            const remaining = current.filter((a) => !sendBatchIds.has(a.localId));
            return {
              ...withStagedListForKey(s, targetThreadKey, remaining),
              isSendingPrompt: false,
              queuedPromptsBySession: {
                ...s.queuedPromptsBySession,
                [key]: [...(s.queuedPromptsBySession[key] ?? []), q],
              },
            };
          });
          return true;
        }

        const demo = await loadDemoFixtures();
        const acc = getOrCreateAccumulator(
          key,
          get().configBySession[key] ?? demo.DEMO_CONFIG_OPTIONS
        );
        const baseSeq = acc.currentMaxSeq() + 1;
        const now = new Date().toISOString();
        acc.append({
          seq: baseSeq,
          ts: now,
          session_id: resolvedSessionId,
          type: 'turn.started',
          payload: { turn_id: `turn_${baseSeq}`, user_message: text, attachments: uploadedAtts },
        });
        set((s) => {
          const current = getStagedListForKey(s, targetThreadKey);
          revokeAttachmentUrls(current.filter((a) => sendBatchIds.has(a.localId)));
          const remaining = current.filter((a) => !sendBatchIds.has(a.localId));
          return {
            ...withStagedListForKey(s, targetThreadKey, remaining),
            isSendingPrompt: false,
            localPromptSend: { key, nonce: (s.localPromptSend?.nonce ?? 0) + 1 },
            chatItemsBySession: { ...s.chatItemsBySession, [key]: acc.snapshot([], false).items },
            sessionsByServer: updateSessionStatusInMap(
              s.sessionsByServer,
              activeServerId,
              resolvedSessionId,
              'running'
            ),
          };
        });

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
          if (
            (get().localQueuedPromptsBySession[key]?.length ?? 0) > 0 &&
            !get().parkedQueueBySession[key]
          ) {
            scheduleLocalQueueDrain(activeServerId, resolvedSessionId, 0);
          }
        }, 280);
        return true;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) {
        if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
        set({ isSendingPrompt: false });
        return false;
      }
      set({ isSendingPrompt: true });

      if (optMsg && pendingUploads.length > 0) {
        optMsg = { ...optMsg, attachments: uploadedAtts };
        upsertOptimisticMessage(activeServerId, resolvedSessionId, optMsg, localId);
      }

      try {
        const res = await bridgeClient.sendPrompt(target, resolvedSessionId, {
          text,
          attachment_ids: uploadedAtts.map((a) => a.attachment_id),
          mode,
        });
        consumeSentAttachments({ isSendingPrompt: false });
        if (res.queued && res.queue_id) {
          if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
          const item: QueuedPromptItem = {
            queue_id: res.queue_id,
            session_id: resolvedSessionId,
            text,
            attachments: uploadedAtts,
            position: res.position || 1,
            created_at: new Date().toISOString(),
          };
          set((s) => {
            const list = s.queuedPromptsBySession[key] ?? [];
            if (list.some((q) => q.queue_id === item.queue_id)) return {};
            return {
              queuedPromptsBySession: {
                ...s.queuedPromptsBySession,
                [key]: [...list, item],
              },
            };
          });
        } else if (optMsg) {
          optMsg = { ...optMsg, turnId: res.turn_id, attachments: uploadedAtts };
          upsertOptimisticMessage(activeServerId, resolvedSessionId, optMsg, localId);
        } else {
          const acc = getOrCreateAccumulator(key, get().configBySession[key] ?? null);
          const fallbackOpt: OptimisticUserMessage = {
            localId,
            turnId: res.turn_id,
            text,
            attachments: uploadedAtts,
            baselineMaxSeq: acc.currentMaxSeq(),
            timestamp: optimisticTimestamp,
          };
          upsertOptimisticMessage(activeServerId, resolvedSessionId, fallbackOpt, localId);
        }
        return true;
      } catch (err) {
        if (optMsg) removeOptimisticMessage(activeServerId, resolvedSessionId, localId, localId);
        set({ isSendingPrompt: false });
        const starting = isAgyStartingError(err);
        get().pushToast({
          kind: starting ? 'info' : 'error',
          title: starting ? '正在连接 agy 运行时…' : '发送消息失败',
          detail: formatBridgeErrorMessage(err),
        });
        return false;
      }
    },

    cancelActiveTurn: async (opts) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      const serverQueued = get().queuedPromptsBySession[key] ?? [];
      const localQueued = get().localQueuedPromptsBySession[key] ?? [];
      const hasAnyQueued = serverQueued.length > 0 || localQueued.length > 0;
      const shouldParkQueue = !opts?.clearQueue && hasAnyQueued;

      if (opts?.clearQueue && localQueued.length > 0) {
        clearQueueDrainTimer(key);
        drainAttemptsByKey.delete(key);
        const nextLocal = { ...get().localQueuedPromptsBySession };
        delete nextLocal[key];
        savePersistedQueues(nextLocal);
        set((s) => ({
          localQueuedPromptsBySession: nextLocal,
          parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false },
        }));
      } else if (shouldParkQueue) {
        clearQueueDrainTimer(key);
        set((s) => ({
          parkedQueueBySession: { ...s.parkedQueueBySession, [key]: true },
        }));
      }

      if (demoMode) {
        const acc = accumulators.get(key);
        const lastUser = (get().chatItemsBySession[key] ?? [])
          .slice()
          .reverse()
          .find((it) => it.kind === 'user_message');

        set((s) => ({
          sessionsByServer: updateSessionStatusInMap(
            s.sessionsByServer,
            activeServerId,
            activeSessionId,
            'idle',
            false
          ),
          parkedBySession: { ...s.parkedBySession, [key]: false },
          chatItemsBySession: acc
            ? { ...s.chatItemsBySession, [key]: acc.snapshot([], true).items }
            : s.chatItemsBySession,
          queuedPromptsBySession: opts?.clearQueue
            ? { ...s.queuedPromptsBySession, [key]: [] }
            : s.queuedPromptsBySession,
        }));
        if (opts?.restoreToDraft && lastUser && lastUser.kind === 'user_message') {
          get().injectComposerDraft(lastUser.text);
        }
        get().pushToast({
          kind: 'info',
          title: shouldParkQueue ? '已停止生成并暂停队列' : '已停止当前生成',
        });
        return;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return;
      try {
        const res = await bridgeClient.cancelTurn(target, activeSessionId, {
          clear_queue: Boolean(opts?.clearQueue),
          dispatch_queued: !opts?.clearQueue && !hasAnyQueued,
        });
        if (opts?.clearQueue) {
          set((s) => ({
            queuedPromptsBySession: { ...s.queuedPromptsBySession, [key]: [] },
          }));
        } else if (Array.isArray(res.queued_prompts)) {
          set((s) => ({
            queuedPromptsBySession: { ...s.queuedPromptsBySession, [key]: res.queued_prompts! },
          }));
        } else if (res.dispatched_queue_id) {
          set((s) => ({
            queuedPromptsBySession: {
              ...s.queuedPromptsBySession,
              [key]: (s.queuedPromptsBySession[key] ?? []).filter(
                (q) => q.queue_id !== res.dispatched_queue_id
              ),
            },
          }));
        }
        if (opts?.restoreToDraft && res.last_user_message) {
          get().injectComposerDraft(res.last_user_message);
        }
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '停止任务失败',
          detail: (err as Error).message,
        });
      }
    },

    cancelQueuedPrompt: async (queueId) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      if (!demoMode) {
        const target = getTarget(get().servers, activeServerId);
        if (target) await bridgeClient.cancelQueuedPrompt(target, activeSessionId, queueId);
      }
      set((s) => {
        const nextServer = (s.queuedPromptsBySession[key] ?? []).filter(
          (q) => q.queue_id !== queueId
        );
        const hasRemaining =
          nextServer.length > 0 || (s.localQueuedPromptsBySession[key]?.length ?? 0) > 0;
        return {
          queuedPromptsBySession: { ...s.queuedPromptsBySession, [key]: nextServer },
          ...(!hasRemaining && s.parkedQueueBySession[key]
            ? { parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false } }
            : {}),
        };
      });
    },

    sendQueuedPromptNow: async (queueId) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      const queuedItem = (get().queuedPromptsBySession[key] ?? []).find(
        (q) => q.queue_id === queueId
      );

      if (demoMode) {
        set((s) => ({
          queuedPromptsBySession: {
            ...s.queuedPromptsBySession,
            [key]: (s.queuedPromptsBySession[key] ?? []).filter((q) => q.queue_id !== queueId),
          },
          sessionsByServer: updateSessionStatusInMap(
            s.sessionsByServer,
            activeServerId,
            activeSessionId,
            'idle',
            false
          ),
        }));
        if (queuedItem) {
          await get().sendPrompt(queuedItem.text, 'auto');
        }
        return;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return;
      try {
        await bridgeClient.sendQueuedPromptNow(target, activeSessionId, queueId);
        set((s) => ({
          queuedPromptsBySession: {
            ...s.queuedPromptsBySession,
            [key]: (s.queuedPromptsBySession[key] ?? []).filter((q) => q.queue_id !== queueId),
          },
        }));
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '立即发送失败',
          detail: (err as Error).message,
        });
      }
    },

    enqueueLocalPrompt: (rawText) => {
      const text = rawText.trim();
      if (!text) return null;
      if (isBlockedLogoutPrompt(text)) {
        get().pushToast({
          kind: 'warning',
          title: '不支持在远程对话中执行 /logout',
          detail: '请在本机终端运行 agy acp --login 管理登录状态。',
        });
        return null;
      }
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return null;
      const key = sessionKey(activeServerId, activeSessionId);
      const existing = get().localQueuedPromptsBySession[key] ?? [];
      const item: LocalQueuedPrompt = {
        queue_id: `lq_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
        session_id: activeSessionId,
        text,
        attachments: [],
        position: existing.length + 1,
        created_at: new Date().toISOString(),
        local: true,
      };
      const nextMap = {
        ...get().localQueuedPromptsBySession,
        [key]: [...existing, item],
      };
      savePersistedQueues(nextMap);
      set({ localQueuedPromptsBySession: nextMap });
      return item;
    },

    updateLocalQueuedPrompt: (queueId, nextText) => {
      const clean = nextText.trim();
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId || !clean) return false;
      const key = sessionKey(activeServerId, activeSessionId);
      const list = get().localQueuedPromptsBySession[key] ?? [];
      if (!list.some((q) => q.queue_id === queueId)) return false;
      const nextList = list.map((q) => (q.queue_id === queueId ? { ...q, text: clean } : q));
      const nextMap = { ...get().localQueuedPromptsBySession, [key]: nextList };
      savePersistedQueues(nextMap);
      set({ localQueuedPromptsBySession: nextMap });
      return true;
    },

    reorderLocalQueuedPrompts: (fromIndex, toIndex) => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      const list = get().localQueuedPromptsBySession[key] ?? [];
      if (list.length < 2) return;
      const reordered = reorderQueueList(list, fromIndex, toIndex).map((item, idx) => ({
        ...item,
        position: idx + 1,
      }));
      const nextMap = { ...get().localQueuedPromptsBySession, [key]: reordered };
      savePersistedQueues(nextMap);
      set({ localQueuedPromptsBySession: nextMap });
    },

    removeLocalQueuedPrompt: (queueId) => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      const nextList = (get().localQueuedPromptsBySession[key] ?? [])
        .filter((q) => q.queue_id !== queueId)
        .map((item, idx) => ({ ...item, position: idx + 1 }));
      const nextMap = { ...get().localQueuedPromptsBySession };
      if (nextList.length > 0) nextMap[key] = nextList;
      else delete nextMap[key];
      savePersistedQueues(nextMap);
      const hasRemaining =
        nextList.length > 0 || (get().queuedPromptsBySession[key]?.length ?? 0) > 0;
      if (nextList.length === 0) {
        clearQueueDrainTimer(key);
        drainAttemptsByKey.delete(key);
      }
      set((s) => ({
        localQueuedPromptsBySession: nextMap,
        ...(!hasRemaining && s.parkedQueueBySession[key]
          ? { parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false } }
          : {}),
      }));
    },

    clearQueuedPrompts: async () => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      clearQueueDrainTimer(key);
      drainAttemptsByKey.delete(key);
      const nextLocal = { ...get().localQueuedPromptsBySession };
      delete nextLocal[key];
      savePersistedQueues(nextLocal);
      set((s) => ({
        localQueuedPromptsBySession: nextLocal,
        parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false },
      }));
      const serverItems = get().queuedPromptsBySession[key] ?? [];
      for (const item of serverItems) {
        await get().cancelQueuedPrompt(item.queue_id);
      }
    },

    setQueueParked: (sessionKeyStr, parked) => {
      if (parked) clearQueueDrainTimer(sessionKeyStr);
      set((s) => ({
        parkedQueueBySession: { ...s.parkedQueueBySession, [sessionKeyStr]: parked },
      }));
    },

    resumeQueuedPrompts: async () => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      drainAttemptsByKey.delete(key);
      set((s) => ({
        parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false },
      }));
      if (!isSessionCurrentlyIdle(activeServerId, activeSessionId)) return;
      const serverHead = (get().queuedPromptsBySession[key] ?? [])[0];
      if (serverHead) {
        await get().promoteQueuedRun(serverHead.queue_id);
        return;
      }
      if ((get().localQueuedPromptsBySession[key]?.length ?? 0) > 0) {
        await drainNextLocalQueuedPrompt(activeServerId, activeSessionId);
      }
    },

    promoteQueuedRun: async (queueId) => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      if (promotingQueueKeys.has(key)) return;
      promotingQueueKeys.add(key);
      clearQueueDrainTimer(key);
      drainAttemptsByKey.delete(key);
      set((s) =>
        s.parkedQueueBySession[key]
          ? { parkedQueueBySession: { ...s.parkedQueueBySession, [key]: false } }
          : {}
      );
      try {
        const localList = get().localQueuedPromptsBySession[key] ?? [];
        const localItem = localList.find((q) => q.queue_id === queueId);
        if (localItem) {
          const rest = localList.filter((q) => q.queue_id !== queueId);
          const nextMap = { ...get().localQueuedPromptsBySession };
          if (rest.length > 0) nextMap[key] = rest;
          else delete nextMap[key];
          savePersistedQueues(nextMap);
          set({ localQueuedPromptsBySession: nextMap });
          const ok = await get().sendPrompt(localItem.text, 'auto');
          if (!ok) {
            set((s) => {
              const cur = s.localQueuedPromptsBySession[key] ?? [];
              if (cur.some((q) => q.queue_id === localItem.queue_id)) return {};
              const restored = { ...s.localQueuedPromptsBySession, [key]: [localItem, ...cur] };
              savePersistedQueues(restored);
              return { localQueuedPromptsBySession: restored };
            });
          }
          return;
        }
        await get().sendQueuedPromptNow(queueId);
      } finally {
        promotingQueueKeys.delete(key);
      }
    },

    editQueuedPrompt: async (queueId, currentDraft = '') => {
      const { activeServerId, activeSessionId } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      const localItem = (get().localQueuedPromptsBySession[key] ?? []).find(
        (q) => q.queue_id === queueId
      );
      if (localItem) {
        get().removeLocalQueuedPrompt(queueId);
        get().injectComposerDraft(withPreEditDraft(localItem.text, currentDraft));
        return;
      }
      const serverItem = (get().queuedPromptsBySession[key] ?? []).find(
        (q) => q.queue_id === queueId
      );
      if (!serverItem) return;
      try {
        await get().cancelQueuedPrompt(queueId);
        get().injectComposerDraft(withPreEditDraft(serverItem.text, currentDraft));
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '无法编辑排队消息',
          detail: (err as Error).message,
        });
      }
    },

    dismissSessionSecurityWarning: (serverId, sessionId) => {
      const key = sessionKey(serverId, sessionId);
      set((s) => {
        if (!s.securityWarningBySession[key]) return {};
        const next = { ...s.securityWarningBySession };
        delete next[key];
        return { securityWarningBySession: next };
      });
    },

    reloadSessionEvents: async (serverId, sessionId) => {
      if (get().demoMode) return;
      const target = getTarget(get().servers, serverId);
      if (!target) return;
      const key = sessionKey(serverId, sessionId);
      const historyLoad = beginSessionHistoryLoad(key);
      try {
        const history = await getSessionHistory(target, sessionId);
        if (sessionHistoryLoads.get(key) !== historyLoad) return;
        const config = get().configBySession[key] ?? null;
        const acc = getOrCreateAccumulator(key, config);
        acc.replaceHistory(history, config, historyLoad.liveAfterSeq);
        const existingOpts = optimisticBySession.get(key) ?? [];
        const remainingOpts = existingOpts.filter((o) => !acc.isConfirmedByServer(o));
        if (remainingOpts.length > 0) {
          optimisticBySession.set(key, remainingOpts);
        } else {
          optimisticBySession.delete(key);
        }
        const sess = (get().sessionsByServer[serverId] ?? []).find(
          (s) => s.session_id === sessionId
        );
        const isIdle = sess
          ? sess.status === 'idle' || sess.status === 'error' || Boolean(sess.parked_waiting_subagents)
          : true;
        const snap = acc.snapshot(remainingOpts, isIdle);
        set((s) => ({
          chatItemsBySession: { ...s.chatItemsBySession, [key]: snap.items },
          contextUsageBySession: updateSessionValue(
            s.contextUsageBySession, key, snap.latestContextUsage ?? (acc.hasRewindUsage ? null : undefined)
          ),
          metricsBySession: updateSessionValue(
            s.metricsBySession, key, snap.latestSessionMetrics ?? (acc.hasRewindMetrics ? null : undefined)
          ),
        }));
      } catch {
        // non-fatal background reload
      } finally {
        if (sessionHistoryLoads.get(key) === historyLoad) sessionHistoryLoads.delete(key);
      }
    },

    rewindSession: async (targetSeq, editText) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId || targetSeq <= 0) return false;
      const key = sessionKey(activeServerId, activeSessionId);

      if (demoMode) {
        const demo = await loadDemoFixtures();
        const fallbackCfg = get().configBySession[key] ?? demo.DEMO_CONFIG_OPTIONS;
        const acc = getOrCreateAccumulator(key, fallbackCfg);
        const raw = acc.getOrderedEvents();
        const targetItem = (get().chatItemsBySession[key] ?? []).find(
          (it) => it.kind === 'user_message' && it.seq === targetSeq
        );
        const restoredText = targetItem && targetItem.kind === 'user_message' ? targetItem.text : '';
        const kept = raw.filter((ev) => ev.seq < targetSeq);
        acc.reset(kept, fallbackCfg);
        set((s) => ({
          chatItemsBySession: { ...s.chatItemsBySession, [key]: acc.snapshot([], true).items },
          queuedPromptsBySession: { ...s.queuedPromptsBySession, [key]: [] },
          sessionsByServer: updateSessionStatusInMap(
            s.sessionsByServer,
            activeServerId,
            activeSessionId,
            'idle',
            false
          ),
        }));
        if (editText && editText.trim()) {
          await get().sendPrompt(editText.trim(), 'auto');
          get().pushToast({ kind: 'success', title: '已修改并重新发送' });
        } else {
          if (restoredText) {
            get().injectComposerDraft(restoredText);
          }
          get().pushToast({ kind: 'info', title: '已回退并将内容恢复到输入框' });
        }
        return true;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return false;
      try {
        const res = await bridgeClient.rewindSession(target, activeSessionId, {
          target_seq: targetSeq,
          ...(editText !== undefined ? { edit_text: editText } : {}),
        });
        const appliedLive =
          res.rewind_event_seq && getServerLastAckedSeq(activeServerId) >= res.rewind_event_seq;
        if (!appliedLive) {
          const session = res.session;
          if (session) {
            set((s) => ({
              sessionsByServer: {
                ...s.sessionsByServer,
                [activeServerId]: upsertSession(s.sessionsByServer[activeServerId] ?? [], session),
              },
              queuedPromptsBySession: { ...s.queuedPromptsBySession, [key]: [] },
            }));
          }
          await get().reloadSessionEvents(activeServerId, activeSessionId);
        }
        if (editText && editText.trim()) {
          get().pushToast({ kind: 'success', title: '已修改并重新发送' });
        } else {
          const active = get();
          if (res.restored_text && active.activeServerId === activeServerId && active.activeSessionId === activeSessionId) {
            get().injectComposerDraft(res.restored_text);
          }
          get().pushToast({ kind: 'info', title: '已回退并将内容恢复到输入框' });
        }
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '回退失败',
          detail: (err as Error).message,
        });
        return false;
      }
    },

    forkSession: async (opts) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return null;
      const sourceKey = sessionKey(activeServerId, activeSessionId);
      const sourceSess = (get().sessionsByServer[activeServerId] ?? []).find(
        (s) => s.session_id === activeSessionId
      );

      if (demoMode) {
        const now = new Date().toISOString();
        const newSid = `sess_branch_${Date.now().toString(36)}`;
        const srcAcc = accumulators.get(sourceKey);
        const srcEvents = srcAcc ? srcAcc.getOrderedEvents() : [];
        const cutoff = opts?.upToSeq && opts.upToSeq > 0 ? opts.upToSeq : Number.MAX_SAFE_INTEGER;
        const copied = srcEvents
          .filter((ev) => ev.seq <= cutoff)
          .map((ev) => ({ ...ev, session_id: newSid }));
        const existingBranches = computeLocalBranches(
          get().sessionsByServer[activeServerId] ?? [],
          activeSessionId
        );
        const branchLabel = opts?.branchLabel || `分支 ${existingBranches.length}`;
        const forkedSess: SessionSummary = {
          ...(sourceSess ?? {
            session_id: newSid,
            project_id: '',
            cwd: 'C:\\Users\\dev\\workspace\\agy-mobile',
            pool: 'standard',
            title: 'Branched Thread',
            status: 'idle' as const,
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
          }),
          session_id: newSid,
          title: opts?.title || `${sourceSess?.title || 'Thread'} (${branchLabel})`,
          status: 'idle',
          parent_session_id: activeSessionId,
          branch_from_seq: opts?.upToSeq ?? (srcEvents[srcEvents.length - 1]?.seq || 0),
          branch_label: branchLabel,
          created_at: now,
          updated_at: now,
        };
        const demo = await loadDemoFixtures();
        const newKey = sessionKey(activeServerId, newSid);
        const newAcc = getOrCreateAccumulator(
          newKey,
          get().configBySession[sourceKey] ?? demo.DEMO_CONFIG_OPTIONS
        );
        newAcc.reset(copied, get().configBySession[sourceKey] ?? demo.DEMO_CONFIG_OPTIONS);
        const nextSessions = [forkedSess, ...(get().sessionsByServer[activeServerId] ?? [])];
        const tree = computeLocalBranches(nextSessions, newSid);
        const nextBranchesBySession = { ...get().branchesBySession };
        for (const b of tree) {
          nextBranchesBySession[sessionKey(activeServerId, b.session_id)] = tree;
        }
        set((s) => ({
          sessionsByServer: {
            ...s.sessionsByServer,
            [activeServerId]: nextSessions,
          },
          activeSessionId: newSid,
          chatItemsBySession: { ...s.chatItemsBySession, [newKey]: newAcc.snapshot([], true).items },
          configBySession: {
            ...s.configBySession,
            [newKey]: s.configBySession[sourceKey] ?? demo.DEMO_CONFIG_OPTIONS,
          },
          commandsBySession: {
            ...s.commandsBySession,
            [newKey]: s.commandsBySession[sourceKey] ?? demo.DEMO_SLASH_COMMANDS,
          },
          branchesBySession: nextBranchesBySession,
        }));
        get().pushToast({ kind: 'success', title: `已创建新分支「${branchLabel}」` });
        return forkedSess;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return null;
      try {
        const res = await bridgeClient.forkSession(target, activeSessionId, {
          ...(opts?.upToSeq ? { up_to_seq: opts.upToSeq } : {}),
          ...(opts?.title ? { title: opts.title } : {}),
          ...(opts?.branchLabel ? { branch_label: opts.branchLabel } : {}),
          ...(opts?.initialPrompt ? { initial_prompt: opts.initialPrompt } : {}),
        });
        const forked = res.session;
        set((s) => ({
          sessionsByServer: {
            ...s.sessionsByServer,
            [activeServerId]: upsertSession(s.sessionsByServer[activeServerId] ?? [], forked),
          },
        }));
        await get().selectSession(activeServerId, forked.session_id);
        await get().refreshSessionBranches(activeServerId, forked.session_id);
        get().pushToast({
          kind: 'success',
          title: `已切换到新分支${forked.branch_label ? `「${forked.branch_label}」` : ''}`,
        });
        return forked;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '创建分支失败',
          detail: (err as Error).message,
        });
        return null;
      }
    },

    refreshSessionBranches: async (serverId, sessionId) => {
      const srvId = serverId ?? get().activeServerId;
      const sid = sessionId ?? get().activeSessionId;
      if (!sid) return;
      const key = sessionKey(srvId, sid);

      if (get().demoMode) {
        const tree = computeLocalBranches(get().sessionsByServer[srvId] ?? [], sid);
        set((s) => {
          const next = { ...s.branchesBySession };
          for (const b of tree) {
            next[sessionKey(srvId, b.session_id)] = tree;
          }
          next[key] = tree;
          return { branchesBySession: next };
        });
        return;
      }

      const target = getTarget(get().servers, srvId);
      if (!target) return;
      try {
        const res = await bridgeClient.listSessionBranches(target, sid);
        if (res.branches.length > 0) {
          set((s) => {
            const next = { ...s.branchesBySession };
            for (const b of res.branches) {
              next[sessionKey(srvId, b.session_id)] = res.branches;
            }
            next[key] = res.branches;
            return { branchesBySession: next };
          });
        }
      } catch {
        // Older bridge without /branches — fall back to client-side parent_session_id tree
        const tree = computeLocalBranches(get().sessionsByServer[srvId] ?? [], sid);
        if (tree.length > 1) {
          set((s) => ({
            branchesBySession: { ...s.branchesBySession, [key]: tree },
          }));
        }
      }
    },

    askBtw: async (question, targetOverride) => {
      const clean = question.trim();
      if (!clean) return false;
      const stateNow = get();
      const targetServerId = targetOverride?.serverId ?? stateNow.activeServerId;
      const targetSessionId =
        targetOverride !== undefined ? targetOverride.sessionId : stateNow.activeSessionId;
      const demoMode = stateNow.demoMode;
      const tk = composerThreadKey(targetServerId, targetSessionId);
      const cardId = `btw_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`;

      const writeCard = (card: BtwCardState, requireMatchId?: string): boolean => {
        if (requireMatchId && get().btwCardBySession[tk]?.id !== requireMatchId) {
          return false;
        }
        set((s) => {
          if (requireMatchId && s.btwCardBySession[tk]?.id !== requireMatchId) return {};
          const activeKey = composerThreadKey(s.activeServerId, s.activeSessionId);
          return {
            btwCardBySession: { ...s.btwCardBySession, [tk]: card },
            ...(activeKey === tk ? { btwCard: card } : {}),
          };
        });
        return true;
      };

      if (!demoMode && !targetSessionId) {
        writeCard({
          id: cardId,
          serverId: targetServerId,
          sessionId: '',
          question: clean,
          answer: '',
          status: 'error',
          error: '请先打开或开始一个会话后再使用 /btw 侧边提问。',
        });
        return false;
      }

      writeCard({
        id: cardId,
        serverId: targetServerId,
        sessionId: targetSessionId ?? '',
        question: clean,
        answer: '',
        status: 'loading',
      });

      if (demoMode) {
        await new Promise((resolve) => setTimeout(resolve, 180));
        return writeCard(
          {
            id: cardId,
            serverId: targetServerId,
            sessionId: targetSessionId ?? '',
            question: clean,
            answer: `**侧边快答（不污染主上下文）**：\n\n针对「${clean}」，当前主任务仍在独立运行。你可以直接复制此回答，或点击下方将其转为主对话继续深入。`,
            status: 'done',
            durationMs: 180,
          },
          cardId
        );
      }

      if (!targetSessionId) return false;

      const target = getTarget(get().servers, targetServerId);
      if (!target) {
        writeCard(
          {
            id: cardId,
            serverId: targetServerId,
            sessionId: targetSessionId,
            question: clean,
            answer: '',
            status: 'error',
            error: '当前未连接到服务器。',
          },
          cardId
        );
        return false;
      }

      try {
        const res = await bridgeClient.askSessionBtw(target, targetSessionId, clean);
        return writeCard(
          {
            id: cardId,
            serverId: targetServerId,
            sessionId: targetSessionId,
            question: res.question || clean,
            answer: res.answer || '（无回答内容）',
            status: 'done',
            durationMs: res.duration_ms,
          },
          cardId
        );
      } catch (err) {
        writeCard(
          {
            id: cardId,
            serverId: targetServerId,
            sessionId: targetSessionId,
            question: clean,
            answer: '',
            status: 'error',
            error: formatBridgeErrorMessage(err),
          },
          cardId
        );
        return false;
      }
    },

    dismissBtwCard: (serverIdOverride, sessionIdOverride) =>
      set((s) => {
        const targetServerId = serverIdOverride ?? s.activeServerId;
        const targetSessionId =
          sessionIdOverride !== undefined ? sessionIdOverride : s.activeSessionId;
        const tk = composerThreadKey(targetServerId, targetSessionId);
        const activeKey = composerThreadKey(s.activeServerId, s.activeSessionId);
        const nextMap = omitKeys(s.btwCardBySession, new Set([tk]));
        return {
          ...(nextMap !== s.btwCardBySession ? { btwCardBySession: nextMap } : {}),
          ...(activeKey === tk ? { btwCard: null } : {}),
        };
      }),

    retryBtwCard: async () => {
      const s = get();
      const tk = composerThreadKey(s.activeServerId, s.activeSessionId);
      const card = getBtwForKey(s, tk);
      if (!card) return false;
      return get().askBtw(card.question, {
        serverId: card.serverId ?? s.activeServerId,
        sessionId: card.sessionId ? card.sessionId : null,
      });
    },

    sendBtwToMain: async () => {
      const s = get();
      const activeServerId = s.activeServerId;
      const activeSessionId = s.activeSessionId;
      const tk = composerThreadKey(activeServerId, activeSessionId);
      const card = getBtwForKey(s, tk);
      if (!card) return;
      const cardServerId = card.serverId ?? activeServerId;
      if (cardServerId !== activeServerId || card.sessionId !== (activeSessionId ?? '')) {
        return;
      }
      const ok = await get().sendPrompt(card.question, 'auto');
      if (!ok) return;
      set((cur) => {
        const latestCard = cur.btwCardBySession[tk] ?? cur.btwCard;
        if (!latestCard || latestCard.id !== card.id) return {};
        const nextMap = omitKeys(cur.btwCardBySession, new Set([tk]));
        const curActiveKey = composerThreadKey(cur.activeServerId, cur.activeSessionId);
        return {
          ...(nextMap !== cur.btwCardBySession ? { btwCardBySession: nextMap } : {}),
          ...(curActiveKey === tk ? { btwCard: null } : {}),
        };
      });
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

    allowAllInSession: async (serverId, sessionId) => {
      const key = sessionKey(serverId, sessionId);
      if (get().demoMode) {
        const demo = await loadDemoFixtures();
        set((s) => {
          const curCfg = s.configBySession[key] ?? demo.DEMO_CONFIG_OPTIONS;
          return {
            configBySession: {
              ...s.configBySession,
              [key]: { ...curCfg, current_mode_id: 'bypass', auto_approve_all: true },
            },
            sessionsByServer: {
              ...s.sessionsByServer,
              [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
                sess.session_id === sessionId
                  ? { ...sess, mode: 'bypass', auto_approve_all: true, status: 'idle' }
                  : sess
              ),
            },
            pendingPermissions: s.pendingPermissions.filter(
              (p) => !(p.server_id === serverId && p.session_id === sessionId)
            ),
          };
        });
        syncTrayFromState(get());
        get().pushToast({
          kind: 'success',
          title: '已为当前会话开启全部允许',
        });
        return;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) return;
      try {
        const res = await bridgeClient.patchSessionConfig(target, sessionId, {
          mode: 'bypass',
          auto_approve_all: true,
        });
        set((s) => ({
          configBySession: { ...s.configBySession, [key]: { ...res.config, auto_approve_all: true } },
          sessionsByServer: res.session
            ? {
                ...s.sessionsByServer,
                [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], {
                  ...res.session,
                  auto_approve_all: true,
                }),
              }
            : {
                ...s.sessionsByServer,
                [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
                  sess.session_id === sessionId
                    ? { ...sess, mode: 'bypass', auto_approve_all: true }
                    : sess
                ),
              },
          pendingPermissions: s.pendingPermissions.filter(
            (p) => !(p.server_id === serverId && p.session_id === sessionId)
          ),
        }));
        syncTrayFromState(get());
        get().pushToast({
          kind: 'success',
          title: '已为当前会话开启全部允许',
        });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '开启全部允许失败',
          detail: (err as Error).message,
        });
      }
    },

    refreshSystemPermissions: async (serverId) => {
      const sid = serverId ?? get().activeServerId;
      if (get().demoMode) return;
      const target = getTarget(get().servers, sid);
      if (!target) return;
      try {
        const res = await bridgeClient.getSystemPermissions(target);
        set((s) => ({
          globalAutoApproveByServer: {
            ...s.globalAutoApproveByServer,
            [sid]: res.auto_approve_all,
          },
        }));
      } catch {
        // Older bridge without /api/v1/system/permissions — keep default false quietly
      }
    },

    setGlobalAutoApproveAll: async (enabled) => {
      const sid = get().activeServerId;
      if (get().demoMode) {
        set((s) => ({
          globalAutoApproveByServer: {
            ...s.globalAutoApproveByServer,
            [sid]: enabled,
          },
          pendingPermissions: enabled
            ? s.pendingPermissions.filter((p) => p.server_id !== sid)
            : s.pendingPermissions,
        }));
        if (enabled) syncTrayFromState(get());
        get().pushToast({
          kind: 'success',
          title: enabled ? '已开启全局自动审批' : '已关闭全局自动审批',
        });
        return;
      }

      const target = getTarget(get().servers, sid);
      if (!target) return;
      try {
        const res = await bridgeClient.setSystemPermissions(target, { auto_approve_all: enabled });
        set((s) => ({
          globalAutoApproveByServer: {
            ...s.globalAutoApproveByServer,
            [sid]: res.auto_approve_all,
          },
          pendingPermissions: res.auto_approve_all
            ? s.pendingPermissions.filter((p) => p.server_id !== sid)
            : s.pendingPermissions,
        }));
        if (res.auto_approve_all) syncTrayFromState(get());
        get().pushToast({
          kind: 'success',
          title: res.auto_approve_all
            ? '已开启全局自动审批'
            : '已关闭全局自动审批',
        });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '更新全局权限设置失败',
          detail: (err as Error).message,
        });
      }
    },

    refreshRightPane: async (opts) => {
      if (get().demoMode) return;
      const snapState = get();
      const { activeServerId, activeSessionId, diffStaged } = snapState;
      const target = getTarget(snapState.servers, activeServerId);
      if (!target) return;

      const projectId = resolveActiveProjectId(snapState);
      const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
      const reqId = ++asyncReqSeq.rightPane;

      if (!projectId) {
        if (!activeSessionId) {
          set({ ...EMPTY_RIGHT_PANE_STATE, rightPaneLoading: false });
          return;
        }
        set({ ...EMPTY_RIGHT_PANE_STATE, rightPaneLoading: true });
        try {
          const actRes = await bridgeClient
            .getSessionActivity(target, activeSessionId)
            .catch(() => null);
          const cur = get();
          if (
            asyncReqSeq.rightPane !== reqId ||
            cur.activeServerId !== activeServerId ||
            cur.activeSessionId !== activeSessionId
          ) {
            return;
          }
          set((s) => ({
            ...(actRes?.activity
              ? { activityBySession: { ...s.activityBySession, [key]: actRes.activity } }
              : {}),
            ...(actRes
              ? {
                  queuedPromptsBySession: {
                    ...s.queuedPromptsBySession,
                    [key]: actRes.queued_prompts,
                  },
                }
              : {}),
            rightPaneLoading: false,
          }));
        } catch {
          if (asyncReqSeq.rightPane === reqId) set({ rightPaneLoading: false });
        }
        return;
      }

      set({ rightPaneLoading: true });
      const activeWorktreePath = resolveActiveWorktreePath(snapState, projectId);
      const wtOpts = activeWorktreePath ? { worktreePath: activeWorktreePath } : undefined;
      try {
        const [gitStatus, diffRes, gitLog, rootTree, actRes] = await Promise.all([
          (wtOpts
            ? bridgeClient.getGitStatus(target, projectId, wtOpts)
            : bridgeClient.getGitStatus(target, projectId)
          ).catch(() => null),
          bridgeClient
            .getGitDiff(target, projectId, {
              staged: diffStaged,
              ...(activeWorktreePath ? { worktreePath: activeWorktreePath } : {}),
            })
            .catch(() => ({
              path: '',
              staged: diffStaged,
              diff: '',
              truncated: false,
            })),
          (wtOpts
            ? bridgeClient.getGitLog(target, projectId, 25, wtOpts)
            : bridgeClient.getGitLog(target, projectId, 25)
          ).catch(() => []),
          bridgeClient.getProjectTree(target, projectId, '').catch(() => ({
            project_id: projectId,
            path: '',
            entries: [],
          })),
          activeSessionId
            ? bridgeClient.getSessionActivity(target, activeSessionId).catch(() => null)
            : Promise.resolve(null),
        ]);
        const cur = get();
        if (
          asyncReqSeq.rightPane !== reqId ||
          cur.activeServerId !== activeServerId ||
          cur.activeSessionId !== activeSessionId ||
          cur.diffStaged !== diffStaged ||
          resolveActiveProjectId(cur) !== projectId ||
          resolveActiveWorktreePath(cur, projectId) !== activeWorktreePath
        ) {
          return;
        }
        const diffFiles = parseUnifiedDiff(diffRes.diff);
        projectFileIndexCache.delete(`${activeServerId}::${projectId}`);
        if (opts?.refreshFiles) {
          void get().ensureWorkspaceFileIndex({ refresh: true });
        }
        set((s) => ({
          gitStatus,
          diffFiles,
          gitDiffTruncated: Boolean(diffRes.truncated),
          selectedDiffPath:
            diffFiles.find((f) => f.path === s.selectedDiffPath)?.path ?? diffFiles[0]?.path ?? null,
          gitLog,
          fileTreeByPath: { ...s.fileTreeByPath, '': rootTree.entries },
          workspaceFileIndex: Array.from(
            new Set([...s.workspaceFileIndex, ...rootTree.entries.map((e) => e.path)])
          ),
          ...(actRes?.activity && key
            ? { activityBySession: { ...s.activityBySession, [key]: actRes.activity } }
            : {}),
          ...(actRes && key
            ? {
                queuedPromptsBySession: {
                  ...s.queuedPromptsBySession,
                  [key]: actRes.queued_prompts,
                },
              }
            : {}),
          rightPaneLoading: false,
        }));
      } catch {
        if (asyncReqSeq.rightPane === reqId) set({ rightPaneLoading: false });
      }
    },

    openFileInDiff: async (path, staged) => {
      set({
        selectedDiffPath: path,
        rightPaneTab: 'diff',
        rightPaneOpen: true,
        diffStaged: staged,
      });
      schedulePersistLayout(get());
      if (!get().demoMode) {
        await get().refreshRightPane();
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
      const snapState = get();
      const serverId = snapState.activeServerId;
      const target = getTarget(snapState.servers, serverId);
      const projectId = resolveActiveProjectId(snapState);
      if (!target || !projectId) return;
      const reqId = ++asyncReqSeq.treePath;
      const res = await bridgeClient.getProjectTree(target, projectId, path);
      const cur = get();
      if (
        asyncReqSeq.treePath !== reqId ||
        cur.activeServerId !== serverId ||
        resolveActiveProjectId(cur) !== projectId
      ) {
        return;
      }
      set((s) => ({
        fileTreeByPath: { ...s.fileTreeByPath, [path]: res.entries },
        workspaceFileIndex: Array.from(
          new Set([...s.workspaceFileIndex, ...res.entries.map((e) => e.path)])
        ),
      }));
    },

    openProjectFile: async (path, opts) => {
      const lineRange = opts?.lineRange ?? null;
      if (get().demoMode) {
        const demo = await loadDemoFixtures();
        const found = demo.DEMO_FILES_BY_PATH[path];
        const projectId = opts?.projectId || resolveActiveProjectId(get()) || 'proj_agy';
        set((s) => ({
          selectedFile: found ?? {
            project_id: projectId,
            path,
            language: '',
            is_binary: false,
            truncated: false,
            size: 120,
            message: '',
            content: `// Preview of ${path}\nexport const demoFile = true;\n`,
          },
          selectedFileHighlight: lineRange,
          ...(opts?.focusPreview
            ? {
                rightPaneOpen: true,
                rightPaneTab: 'files' as const,
                selectedFileFocusNonce: s.selectedFileFocusNonce + 1,
              }
            : {}),
        }));
        return;
      }
      const snapState = get();
      const serverId = snapState.activeServerId;
      const target = getTarget(snapState.servers, serverId);
      const projectId = opts?.projectId || resolveActiveProjectId(snapState);
      if (!target || !projectId) return;
      const reqId = ++asyncReqSeq.openFile;
      const file = await bridgeClient.getProjectFile(target, projectId, path);
      const cur = get();
      if (
        asyncReqSeq.openFile !== reqId ||
        cur.activeServerId !== serverId ||
        (!opts?.projectId && resolveActiveProjectId(cur) !== projectId)
      ) {
        return;
      }
      set((s) => ({
        selectedFile: file,
        selectedFileHighlight: lineRange,
        ...(opts?.focusPreview
          ? {
              rightPaneOpen: true,
              rightPaneTab: 'files' as const,
              selectedFileFocusNonce: s.selectedFileFocusNonce + 1,
            }
          : {}),
      }));
    },

    openFileLink: async (rawHref) => {
      const classified = classifyMarkdownHref(rawHref);
      if (classified.kind !== 'file') {
        if (classified.kind === 'unsafe') {
          get().pushToast({
            kind: 'warning',
            title: '已拦截不支持的链接',
            detail: classified.reason,
          });
        }
        return false;
      }

      const state = get();
      const projects = state.projectsByServer[state.activeServerId] ?? [];
      const sessions = state.sessionsByServer[state.activeServerId] ?? [];
      const activeSession = sessions.find((s) => s.session_id === state.activeSessionId) ?? null;

      let activeProjectId: string | null = null;
      if (activeSession) {
        if (activeSession.project_id) {
          activeProjectId = activeSession.project_id;
        } else if (activeSession.cwd) {
          activeProjectId = findProjectIdForCwd(activeSession.cwd, projects);
        }
      } else {
        activeProjectId = normalizeProjectTarget(state.draftProjectId) || null;
      }

      const resolved = resolveFileLink(classified.href, { projects, activeProjectId });

      if (resolved.kind === 'blocked') {
        get().pushToast({
          kind: resolved.reason === 'invalid_uri' ? 'warning' : 'error',
          title:
            resolved.reason === 'forbidden_gemini'
              ? '文件链接已拦截（agy ToS）'
              : resolved.reason === 'path_traversal'
                ? '已拦截不安全的文件路径'
                : '无效的文件链接',
          detail: resolved.message,
        });
        return false;
      }

      if (resolved.kind === 'outside_workspace') {
        get().pushToast({
          kind: 'warning',
          title:
            resolved.reason === 'no_active_project'
              ? '当前无关联工作区'
              : resolved.reason === 'directory_path'
                ? '无法预览目录'
                : '文件位于已授权工作区之外',
          detail: resolved.message,
        });
        return false;
      }

      if (!state.demoMode) {
        const target = getTarget(state.servers, state.activeServerId);
        if (!target) {
          get().pushToast({
            kind: 'warning',
            title: '服务暂不可用',
            detail: '请先连接到 agy-bridge 服务以预览工作区文件。',
          });
          return false;
        }
        set({
          rightPaneOpen: true,
          rightPaneTab: 'files',
          rightPaneLoading: true,
        });
      }

      try {
        await get().openProjectFile(resolved.relativePath, {
          projectId: resolved.projectId,
          lineRange: resolved.lineRange,
          focusPreview: true,
        });
        if (!get().demoMode) {
          set({ rightPaneLoading: false });
          // Lazily populate the Files tree when opening a link in the active right-pane project
          const currentActiveProj = resolveActiveProjectId(get());
          if (currentActiveProj === resolved.projectId) {
            const parentDir = resolved.relativePath.includes('/')
              ? resolved.relativePath.slice(0, resolved.relativePath.lastIndexOf('/'))
              : '';
            if (!get().fileTreeByPath[parentDir]) {
              void get()
                .loadTreePath(parentDir)
                .catch(() => {});
            } else if (get().currentTreePath !== parentDir) {
              set({ currentTreePath: parentDir });
            }
          }
        }
        return true;
      } catch (err) {
        set({ rightPaneLoading: false });
        get().pushToast({
          kind: 'error',
          title: '打开文件失败',
          detail: (err as Error).message || resolved.relativePath,
        });
        return false;
      }
    },

    searchSessions: async (serverId, query, opts) => {
      const q = query.trim();
      if (!q) {
        return { query: '', results: [], truncated: false };
      }
      const state = get();
      if (state.unsupportedCapabilitiesByServer[serverId]?.sessionSearch) {
        return { query: q, results: [], truncated: false, unsupported: true };
      }
      if (state.demoMode) {
        return { query: q, results: [], truncated: false };
      }
      const target = getTarget(state.servers, serverId);
      if (!target) {
        return { query: q, results: [], truncated: false };
      }
      const res = await bridgeClient.searchSessions(target, {
        q,
        limit: opts?.limit,
        includeArchived: opts?.includeArchived,
        signal: opts?.signal,
      });
      if (res.unsupported) {
        set((s) => ({
          unsupportedCapabilitiesByServer: {
            ...s.unsupportedCapabilitiesByServer,
            [serverId]: { ...s.unsupportedCapabilitiesByServer[serverId], sessionSearch: true },
          },
        }));
      }
      return res;
    },

    searchWorkspaceFiles: async (query, opts) => {
      if (opts?.signal?.aborted) return null;
      const state = get();
      const serverId = state.activeServerId;
      const projectId = resolveActiveProjectId(state);

      if (state.demoMode) {
        const files = state.workspaceFileIndex.map(toIndexedFile);
        return {
          project_id: projectId ?? '',
          path: '',
          files,
          total: files.length,
          truncated: false,
        };
      }

      const target = getTarget(state.servers, serverId);
      if (!target || !projectId) return null;
      const cacheKey = `${serverId}::${projectId}`;

      const fallbackLegacyTree = async (): Promise<ProjectFilesResponse | null> => {
        const tree = await bridgeClient.getProjectTree(target, projectId, '');
        if (opts?.signal?.aborted) return null;
        const paths = tree.entries.map((e) => e.path);
        const files = tree.entries
          .filter((e) => !e.is_dir)
          .map((e) => toIndexedFile(e.path));
        const normalized = files.length > 0 ? files : paths.map(toIndexedFile);
        if (get().activeServerId === serverId && resolveActiveProjectId(get()) === projectId) {
          set((s) => ({
            fileTreeByPath: { ...s.fileTreeByPath, '': tree.entries },
            workspaceFileIndex: Array.from(new Set([...s.workspaceFileIndex, ...paths])),
          }));
        }
        const trimmed = query.trim().toLowerCase();
        const filtered = trimmed
          ? normalized.filter((f) => f.path.toLowerCase().includes(trimmed))
          : normalized;
        return {
          project_id: projectId,
          path: '',
          files: filtered,
          total: filtered.length,
          truncated: false,
        };
      };

      if (fileIndexUnsupportedServers.has(serverId)) {
        return fallbackLegacyTree();
      }

      const forceRefresh = Boolean(opts?.refresh);
      const cached = forceRefresh ? undefined : projectFileIndexCache.get(cacheKey);
      const cacheFresh = cached !== undefined && Date.now() - cached.fetchedAt < FILE_INDEX_CACHE_TTL_MS;
      if (cacheFresh && !cached.truncated) {
        return {
          project_id: projectId,
          path: '',
          files: cached.files,
          total: cached.files.length,
          truncated: false,
        };
      }

      try {
        const trimmed = query.trim();
        if (cacheFresh && cached.truncated) {
          const filtered = await bridgeClient.listProjectFiles(target, projectId, {
            q: trimmed || undefined,
            limit: opts?.limit ?? 200,
          });
          return opts?.signal?.aborted ? null : filtered;
        }

        const full = await bridgeClient.listProjectFiles(target, projectId, {
          limit: 2000,
          ...(forceRefresh ? { refresh: true } : {}),
        });
        if (opts?.signal?.aborted) return null;
        projectFileIndexCache.set(cacheKey, {
          files: full.files,
          truncated: full.truncated,
          fetchedAt: Date.now(),
        });
        if (get().activeServerId === serverId && resolveActiveProjectId(get()) === projectId) {
          set({ workspaceFileIndex: full.files.map((f) => f.path) });
        }
        if (full.truncated && trimmed) {
          const filtered = await bridgeClient.listProjectFiles(target, projectId, {
            q: trimmed,
            limit: opts?.limit ?? 200,
          });
          return opts?.signal?.aborted ? null : filtered;
        }
        return full;
      } catch (err) {
        if (err instanceof BridgeApiError && (err.status === 404 || err.status === 405)) {
          fileIndexUnsupportedServers.add(serverId);
          return fallbackLegacyTree();
        }
        throw err;
      }
    },

    ensureWorkspaceFileIndex: async (opts) => {
      const state = get();
      if (state.demoMode) return;
      const projectId = resolveActiveProjectId(state);
      if (!projectId) return;
      const cacheKey = `${state.activeServerId}::${projectId}`;
      const forceRefresh = Boolean(opts?.refresh);
      const cached = forceRefresh ? undefined : projectFileIndexCache.get(cacheKey);
      if (cached && Date.now() - cached.fetchedAt < FILE_INDEX_CACHE_TTL_MS && state.workspaceFileIndex.length > 0) {
        return;
      }
      if (fileIndexUnsupportedServers.has(state.activeServerId) && state.workspaceFileIndex.length > 0 && !forceRefresh) {
        return;
      }
      try {
        await get().searchWorkspaceFiles('', {
          limit: 2000,
          ...(forceRefresh ? { refresh: true } : {}),
        });
      } catch (err) {
        get().pushToast({
          kind: 'warning',
          title: '加载工作区文件索引失败',
          detail: (err as Error).message,
        });
      }
    },

    // --- Wave 2: Commit inspection, worktrees, checkpoints & guarded git writes ---
    loadCommitDiff: async (hash, projectIdOverride) => {
      const cleanHash = hash.trim();
      if (!cleanHash) return null;
      const state = get();
      if (state.demoMode) {
        const entry = state.gitLog.find((c) => c.hash === cleanHash || c.short_hash === cleanHash);
        const data: GitShowResponse = {
          hash: entry?.hash ?? cleanHash,
          short_hash: entry?.short_hash ?? cleanHash.slice(0, 7),
          author: entry?.author ?? 'Demo Author',
          date: entry?.date ?? new Date().toISOString(),
          subject: entry?.message ?? `Commit ${cleanHash.slice(0, 7)}`,
          message: entry?.message ?? `Commit ${cleanHash.slice(0, 7)}`,
          body: '',
          stat: '',
          diff: '',
          truncated: false,
        };
        set({ selectedCommitDiff: { hash: cleanHash, loading: false, data, error: null } });
        return data;
      }

      const serverId = state.activeServerId;
      const target = getTarget(state.servers, serverId);
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      if (!target || !projectId) return null;
      const reqId = ++asyncReqSeq.commitDiff;
      set({ selectedCommitDiff: { hash: cleanHash, loading: true, data: null, error: null } });
      try {
        const data = await bridgeClient.getGitShow(target, projectId, cleanHash);
        const cur = get();
        if (
          asyncReqSeq.commitDiff === reqId &&
          cur.activeServerId === serverId &&
          (projectIdOverride || resolveActiveProjectId(cur) === projectId) &&
          cur.selectedCommitDiff?.hash === cleanHash
        ) {
          set({ selectedCommitDiff: { hash: cleanHash, loading: false, data, error: null } });
        }
        return data;
      } catch (err) {
        const msg = isUnsupportedEndpointError(err)
          ? '当前 agy-bridge 版本不支持提交详情查看，请先升级。'
          : (err as Error).message;
        const cur = get();
        if (
          asyncReqSeq.commitDiff === reqId &&
          cur.activeServerId === serverId &&
          cur.selectedCommitDiff?.hash === cleanHash
        ) {
          set({ selectedCommitDiff: { hash: cleanHash, loading: false, data: null, error: msg } });
        }
        return null;
      }
    },

    clearCommitDiff: () => set({ selectedCommitDiff: null }),

    loadWorktrees: async (projectIdOverride, serverIdOverride) => {
      const state = get();
      const serverId = serverIdOverride ?? state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      if (!projectId) return [];
      const pk = projectKey(serverId, projectId);
      if (state.demoMode) return state.worktreesByProject[pk] ?? [];
      if (state.unsupportedCapabilitiesByServer[serverId]?.worktrees) return [];
      const target = getTarget(state.servers, serverId);
      if (!target) return [];

      try {
        const res = await bridgeClient.listWorktrees(target, projectId);
        if (res.unsupported) {
          set((s) => ({
            unsupportedCapabilitiesByServer: {
              ...s.unsupportedCapabilitiesByServer,
              [serverId]: { ...s.unsupportedCapabilitiesByServer[serverId], worktrees: true },
            },
          }));
          return [];
        }
        set((s) => ({
          worktreesByProject: { ...s.worktreesByProject, [pk]: res.worktrees },
        }));
        return res.worktrees;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '加载 Git Worktree 失败',
          detail: (err as Error).message,
        });
        throw err;
      }
    },

    createWorktree: async (projectId, req) => {
      const state = get();
      const serverId = state.activeServerId;
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId) return null;
      try {
        const created = await bridgeClient.createWorktree(target, projectId, req);
        const pk = projectKey(serverId, projectId);
        set((s) => {
          const prev = s.worktreesByProject[pk] ?? [];
          return {
            worktreesByProject: {
              ...s.worktreesByProject,
              [pk]: [...prev.filter((w) => w.path !== created.path), created],
            },
          };
        });
        return created;
      } catch (err) {
        if (isUnsupportedEndpointError(err)) {
          set((s) => ({
            unsupportedCapabilitiesByServer: {
              ...s.unsupportedCapabilitiesByServer,
              [serverId]: { ...s.unsupportedCapabilitiesByServer[serverId], worktrees: true },
            },
          }));
        }
        get().pushToast({
          kind: 'error',
          title: '创建 Worktree 失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持 Git Worktree，请先升级。'
            : (err as Error).message,
        });
        return null;
      }
    },

    deleteWorktree: async (projectId, opts) => {
      const state = get();
      const serverId = state.activeServerId;
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId) return false;
      try {
        await bridgeClient.deleteWorktree(target, projectId, opts);
        const pk = projectKey(serverId, projectId);
        set((s) => ({
          worktreesByProject: {
            ...s.worktreesByProject,
            [pk]: (s.worktreesByProject[pk] ?? []).filter((w) => w.path !== opts.path),
          },
          ...(s.draftWorktreePath === opts.path ? { draftWorktreePath: null } : {}),
        }));
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '删除 Worktree 失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持 Git Worktree，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
    },

    loadCheckpoints: async (serverIdOverride, sessionIdOverride) => {
      const state = get();
      const serverId = serverIdOverride ?? state.activeServerId;
      const sessionId = sessionIdOverride ?? state.activeSessionId;
      if (!sessionId) return [];
      const sk = sessionKey(serverId, sessionId);
      if (state.demoMode) return state.checkpointsBySession[sk] ?? [];
      if (state.unsupportedCapabilitiesByServer[serverId]?.checkpoints) return [];
      const target = getTarget(state.servers, serverId);
      if (!target) return [];

      try {
        const res = await bridgeClient.listCheckpoints(target, sessionId);
        if (res.unsupported) {
          set((s) => ({
            unsupportedCapabilitiesByServer: {
              ...s.unsupportedCapabilitiesByServer,
              [serverId]: { ...s.unsupportedCapabilitiesByServer[serverId], checkpoints: true },
            },
          }));
          return [];
        }
        set((s) => ({
          checkpointsBySession: { ...s.checkpointsBySession, [sk]: res.checkpoints },
        }));
        return res.checkpoints;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '加载检查点列表失败',
          detail: (err as Error).message,
        });
        throw err;
      }
    },

    getCheckpointDiff: async (turnId, opts) => {
      const state = get();
      const serverId = opts?.serverId ?? state.activeServerId;
      const sessionId = opts?.sessionId ?? state.activeSessionId;
      if (!sessionId || state.demoMode) return null;
      const target = getTarget(state.servers, serverId);
      if (!target) return null;
      try {
        return await bridgeClient.getCheckpointDiff(target, sessionId, turnId, opts?.path);
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '加载检查点差异失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持检查点，请先升级。'
            : (err as Error).message,
        });
        return null;
      }
    },

    restoreCheckpoint: async (turnId, opts) => {
      const state = get();
      const serverId = opts?.serverId ?? state.activeServerId;
      const sessionId = opts?.sessionId ?? state.activeSessionId;
      if (!sessionId || state.demoMode) return null;
      const target = getTarget(state.servers, serverId);
      if (!target) return null;
      try {
        const res = await bridgeClient.restoreCheckpoint(target, sessionId, turnId);
        get().pushToast({
          kind: 'success',
          title: '已恢复到指定检查点',
          detail: res.undo_turn_id ? `已自动保存撤销快照：${res.undo_turn_id}` : undefined,
        });
        void get().loadCheckpoints(serverId, sessionId).catch(() => {});
        if (get().activeServerId === serverId && get().activeSessionId === sessionId) {
          void get().refreshRightPane();
        }
        return res;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '恢复检查点失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持检查点，请先升级。'
            : (err as Error).message,
        });
        return null;
      }
    },

    loadGitBranches: async (projectIdOverride, opts) => {
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      if (!projectId) return null;
      const worktreePath = opts?.worktreePath ?? resolveActiveWorktreePath(state, projectId);
      const branchKey = gitBranchCacheKey(serverId, projectId, worktreePath);
      if (state.demoMode) return state.gitBranchesByProject[branchKey] ?? null;
      if (state.unsupportedCapabilitiesByServer[serverId]?.gitBranches) return null;
      const target = getTarget(state.servers, serverId);
      if (!target) return null;

      try {
        const res = await bridgeClient.listGitBranches(target, projectId, { worktreePath });
        if (res.unsupported) {
          set((s) => ({
            unsupportedCapabilitiesByServer: {
              ...s.unsupportedCapabilitiesByServer,
              [serverId]: { ...s.unsupportedCapabilitiesByServer[serverId], gitBranches: true },
            },
          }));
          return null;
        }
        set((s) => ({
          gitBranchesByProject: { ...s.gitBranchesByProject, [branchKey]: res },
        }));
        return res;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '加载 Git 分支失败',
          detail: (err as Error).message,
        });
        throw err;
      }
    },

    gitCheckout: async (req, projectIdOverride) => {
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId || state.demoMode) return false;
      const worktreePath = req.worktree_path ?? resolveActiveWorktreePath(state, projectId);
      try {
        const res = await bridgeClient.gitCheckout(target, projectId, {
          ...req,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        });
        set((s) => ({
          gitStatus: res.status,
          projectsByServer: patchMainProjectGitSummary(
            s.projectsByServer,
            serverId,
            projectId,
            res.status,
            worktreePath
          ),
        }));
        await Promise.all([
          get().refreshRightPane(),
          get().loadGitBranches(projectId, { worktreePath }).catch(() => null),
        ]);
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '切换分支失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持分支切换，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
    },

    gitStage: async (req, projectIdOverride) => {
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId || state.demoMode) return false;
      const worktreePath = req.worktree_path ?? resolveActiveWorktreePath(state, projectId);
      try {
        const res = await bridgeClient.gitStage(target, projectId, {
          ...req,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        });
        set((s) => ({
          gitStatus: res.status,
          projectsByServer: patchMainProjectGitSummary(
            s.projectsByServer,
            serverId,
            projectId,
            res.status,
            worktreePath
          ),
        }));
        await get().refreshRightPane();
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '暂存变更失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持 Git 暂存，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
    },

    gitUnstage: async (req, projectIdOverride) => {
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId || state.demoMode) return false;
      const worktreePath = req.worktree_path ?? resolveActiveWorktreePath(state, projectId);
      try {
        const res = await bridgeClient.gitUnstage(target, projectId, {
          ...req,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        });
        set((s) => ({
          gitStatus: res.status,
          projectsByServer: patchMainProjectGitSummary(
            s.projectsByServer,
            serverId,
            projectId,
            res.status,
            worktreePath
          ),
        }));
        await get().refreshRightPane();
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '取消暂存失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持取消暂存，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
    },

    gitDiscard: async (req, projectIdOverride) => {
      if (!req.paths || req.paths.length === 0) return false;
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId || state.demoMode) return false;
      const worktreePath = req.worktree_path ?? resolveActiveWorktreePath(state, projectId);
      try {
        const res = await bridgeClient.gitDiscard(target, projectId, {
          ...req,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        });
        set((s) => ({
          gitStatus: res.status,
          projectsByServer: patchMainProjectGitSummary(
            s.projectsByServer,
            serverId,
            projectId,
            res.status,
            worktreePath
          ),
        }));
        await get().refreshRightPane();
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '丢弃变更失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持丢弃变更，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
    },

    gitCommit: async (req, projectIdOverride) => {
      const message = req.message.trim();
      if (!message) {
        get().pushToast({ kind: 'warning', title: '请输入提交说明' });
        return false;
      }
      const state = get();
      const serverId = state.activeServerId;
      const projectId = projectIdOverride || resolveActiveProjectId(state);
      const target = getTarget(state.servers, serverId);
      if (!target || !projectId || state.demoMode) return false;
      const worktreePath = req.worktree_path ?? resolveActiveWorktreePath(state, projectId);
      try {
        const res = await bridgeClient.gitCommit(target, projectId, {
          message,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        });
        set((s) => ({
          gitStatus: res.status,
          projectsByServer: patchMainProjectGitSummary(
            s.projectsByServer,
            serverId,
            projectId,
            res.status,
            worktreePath
          ),
        }));
        await Promise.all([
          get().refreshRightPane(),
          get().loadGitBranches(projectId, { worktreePath }).catch(() => null),
        ]);
        return true;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '提交变更失败',
          detail: isUnsupportedEndpointError(err)
            ? '当前 agy-bridge 版本不支持提交变更，请先升级。'
            : (err as Error).message,
        });
        return false;
      }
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
        get().pushToast({ kind: 'success', title: `代理模式已切换为 ${req.mode}` });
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
        title: updated.reload_pending ? '代理设置已保存（空闲时生效）' : '代理设置已生效',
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
        get().pushToast({ kind: 'success', title: '已使用当前系统代理重载 ACP 池' });
        return;
      }
      const target = getTarget(get().servers, sid);
      if (!target) return;
      const updated = await bridgeClient.reloadSystemProxy(target, force);
      set((s) => ({
        servers: s.servers.map((srv) => (srv.id === sid ? { ...srv, proxyStatus: updated } : srv)),
      }));
      get().pushToast({ kind: 'success', title: '代理配置已重载' });
    },

    refreshQuota: async (force = false) => {
      if (get().demoMode) {
        const demo = await loadDemoFixtures();
        set({ quota: demo.DEMO_QUOTA, quotaLoading: false });
        return;
      }
      const serverId = get().activeServerId;
      const target = getTarget(get().servers, serverId);
      if (!target) return;
      const reqId = ++asyncReqSeq.quota;
      set({ quotaLoading: true });
      try {
        const quota = await bridgeClient.getQuota(target, force);
        if (asyncReqSeq.quota !== reqId || get().activeServerId !== serverId) return;
        set({ quota, quotaLoading: false });
      } catch (err) {
        if (asyncReqSeq.quota !== reqId || get().activeServerId !== serverId) return;
        set({ quotaLoading: false });
        get().pushToast({
          kind: 'error',
          title: '加载配额失败',
          detail: (err as Error).message,
        });
      }
    },

    refreshEcosystem: async () => {
      if (get().demoMode) {
        const demo = await loadDemoFixtures();
        set({
          mcpServers: demo.DEMO_MCP_SERVERS,
          mcpAvailable: true,
          plugins: demo.DEMO_PLUGINS,
          pluginsAvailable: true,
          agents: demo.DEMO_AGENTS,
          agentsAvailable: true,
          ecosystemLoading: false,
        });
        return;
      }
      const serverId = get().activeServerId;
      const target = getTarget(get().servers, serverId);
      if (!target) return;
      const reqId = ++asyncReqSeq.ecosystem;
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
      if (asyncReqSeq.ecosystem !== reqId || get().activeServerId !== serverId) return;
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
        get().pushToast({ kind: 'success', title: `已添加 MCP 服务「${req.name}」` });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.addMcpServer(target, req);
      await get().refreshEcosystem();
      get().pushToast({ kind: 'success', title: `已添加 MCP 服务「${req.name}」` });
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
        get().pushToast({ kind: 'success', title: `已安装插件「${targetName}」` });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.installPlugin(target, targetName);
      await get().refreshEcosystem();
      get().pushToast({ kind: 'success', title: `已安装插件「${targetName}」` });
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
          title: '已启动官方 agy acp --login',
          detail: '请在终端窗口中完成 Google 登录，Antigravity 会自动检测登录状态。',
        });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: '无法启动 agy 登录',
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
  status: SessionSummary['status'],
  parkedWaitingSubagents?: boolean
): Record<string, SessionSummary[]> {
  const list = map[serverId];
  if (!list) return map;
  const idx = list.findIndex((s) => s.session_id === sessionId);
  if (idx === -1) return map;
  const cur = list[idx];
  const nextParked =
    parkedWaitingSubagents !== undefined ? parkedWaitingSubagents : cur.parked_waiting_subagents;
  if (cur.status === status && cur.parked_waiting_subagents === nextParked) {
    return map;
  }
  const nextList = [...list];
  nextList[idx] = {
    ...cur,
    status,
    ...(parkedWaitingSubagents !== undefined
      ? { parked_waiting_subagents: parkedWaitingSubagents }
      : {}),
  };
  return { ...map, [serverId]: nextList };
}

export function computeLocalBranches(
  sessions: SessionSummary[],
  sessionId: string
): SessionSummary[] {
  const byId = new Map(sessions.map((s) => [s.session_id, s]));
  const current = byId.get(sessionId);
  if (!current) return [];

  // Walk up parent_session_id to find root (with cycle guard)
  let rootId = current.session_id;
  const visited = new Set<string>([rootId]);
  let cursor = current;
  while (cursor.parent_session_id && byId.has(cursor.parent_session_id) && !visited.has(cursor.parent_session_id)) {
    rootId = cursor.parent_session_id;
    visited.add(rootId);
    cursor = byId.get(rootId)!;
  }

  // Collect all sessions whose ancestor chain reaches rootId
  const family: SessionSummary[] = [];
  for (const s of sessions) {
    let cid = s.session_id;
    const seen = new Set<string>([cid]);
    let match = cid === rootId;
    while (!match && byId.get(cid)?.parent_session_id) {
      const parent = byId.get(cid)!.parent_session_id!;
      if (seen.has(parent) || !byId.has(parent)) break;
      seen.add(parent);
      cid = parent;
      if (cid === rootId) match = true;
    }
    if (match) family.push(s);
  }

  return family.sort((a, b) => (a.created_at || '').localeCompare(b.created_at || ''));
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
