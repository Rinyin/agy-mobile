import type { QueuedPromptItem } from '../types/models';

/**
 * Persisted per-thread composer drafts, prompt history, and local queued runs.
 * Queue draft recovery (`withPreEditDraft`) and bounded auto-drain backoff are adapted from
 * NousResearch/hermes-agent (`use-composer-queue.ts` @ 2c696ead, MIT); the edit-stash shape
 * is adapted from anomalyco/opencode (`queue-panel-machine.ts` @ 8bffead6, MIT).
 */

export const COMPOSER_DRAFT_STORAGE_KEY = 'tern:draft:v1';
export const COMPOSER_HISTORY_STORAGE_KEY = 'tern:history:v1';
export const COMPOSER_QUEUE_STORAGE_KEY = 'tern:queue:v1';

export const COMPOSER_DRAFT_DEBOUNCE_MS = 200;
export const MAX_STORED_DRAFTS = 60;
export const MAX_DRAFT_TEXT_LENGTH = 100_000;
export const MAX_HISTORY_PER_THREAD = 50;
export const MAX_HISTORY_THREADS = 60;
export const MAX_QUEUED_PER_THREAD = 30;
export const MAX_QUEUED_THREADS = 60;
export const MAX_AUTO_DRAIN_ATTEMPTS = 3;
export const AUTO_DRAIN_BASE_BACKOFF_MS = 750;

export interface StoredComposerDraft {
  text: string;
  mode?: string | null;
  autoApproveAll?: boolean;
  updatedAt: number;
}

export interface ComposerDraftInput {
  text: string;
  mode?: string | null;
  autoApproveAll?: boolean;
}

export interface PromptHistoryNavState {
  cursor: number; // -1 = live editing, 0 = most recent history item
  stashedDraft: string | null;
}

export interface LocalQueuedPrompt extends QueuedPromptItem {
  local: true;
}

export interface EditQueueStash {
  queueId: string;
  threadKey: string;
  originalText: string;
  preEditDraft: string;
  preEditCursor: number;
}

interface PendingDraftWrite {
  draft: ComposerDraftInput;
  timer: ReturnType<typeof setTimeout>;
}

const pendingDraftWrites = new Map<string, PendingDraftWrite>();

export function composerThreadKey(serverId: string, sessionId?: string | null): string {
  return `${serverId || 'local'}::${sessionId || '__draft__'}`;
}

function getStorage(): Storage | null {
  if (typeof window === 'undefined') return null;
  try {
    return window.localStorage ?? null;
  } catch {
    return null;
  }
}

function readJsonRecord(key: string): Record<string, unknown> {
  const storage = getStorage();
  if (!storage) return {};
  try {
    const raw = storage.getItem(key);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    return parsed as Record<string, unknown>;
  } catch {
    return {};
  }
}

function writeJsonRecord(key: string, value: Record<string, unknown>): void {
  const storage = getStorage();
  if (!storage) return;
  try {
    if (Object.keys(value).length === 0) {
      storage.removeItem(key);
    } else {
      storage.setItem(key, JSON.stringify(value));
    }
  } catch {
    // Ignore quota or restricted storage errors so typing never fails.
  }
}

function readDraftMap(): Record<string, StoredComposerDraft> {
  const raw = readJsonRecord(COMPOSER_DRAFT_STORAGE_KEY);
  const out: Record<string, StoredComposerDraft> = {};
  for (const [k, v] of Object.entries(raw)) {
    if (!k) continue;
    if (typeof v === 'string') {
      if (v.length > 0) {
        out[k] = { text: v.slice(0, MAX_DRAFT_TEXT_LENGTH), updatedAt: 0 };
      }
      continue;
    }
    if (!v || typeof v !== 'object' || Array.isArray(v)) continue;
    const obj = v as Record<string, unknown>;
    const text = typeof obj.text === 'string' ? obj.text.slice(0, MAX_DRAFT_TEXT_LENGTH) : '';
    const mode = typeof obj.mode === 'string' && obj.mode.trim() ? obj.mode.trim() : null;
    const autoApproveAll = Boolean(obj.autoApproveAll);
    if (!text && !mode && !autoApproveAll) continue;
    out[k] = {
      text,
      ...(mode ? { mode } : {}),
      ...(autoApproveAll ? { autoApproveAll: true } : {}),
      updatedAt: typeof obj.updatedAt === 'number' && Number.isFinite(obj.updatedAt) ? obj.updatedAt : 0,
    };
  }
  return out;
}

function writeDraftMap(map: Record<string, StoredComposerDraft>): void {
  const entries = Object.entries(map);
  if (entries.length > MAX_STORED_DRAFTS) {
    entries.sort((a, b) => b[1].updatedAt - a[1].updatedAt);
    entries.length = MAX_STORED_DRAFTS;
  }
  writeJsonRecord(COMPOSER_DRAFT_STORAGE_KEY, Object.fromEntries(entries));
}

function applyDraftEntry(
  map: Record<string, StoredComposerDraft>,
  threadKey: string,
  draft: ComposerDraftInput,
  now: number
): void {
  const text = draft.text.slice(0, MAX_DRAFT_TEXT_LENGTH);
  const mode = draft.mode?.trim() ? draft.mode.trim() : null;
  const autoApproveAll = Boolean(draft.autoApproveAll);
  if (!text && !mode && !autoApproveAll) {
    delete map[threadKey];
    return;
  }
  map[threadKey] = {
    text,
    ...(mode ? { mode } : {}),
    ...(autoApproveAll ? { autoApproveAll: true } : {}),
    updatedAt: now,
  };
}

export function loadComposerDraft(threadKey: string): StoredComposerDraft | null {
  const pending = pendingDraftWrites.get(threadKey);
  if (pending) {
    const mode = pending.draft.mode?.trim() ? pending.draft.mode.trim() : null;
    const autoApproveAll = Boolean(pending.draft.autoApproveAll);
    if (!pending.draft.text && !mode && !autoApproveAll) return null;
    return {
      text: pending.draft.text.slice(0, MAX_DRAFT_TEXT_LENGTH),
      ...(mode ? { mode } : {}),
      ...(autoApproveAll ? { autoApproveAll: true } : {}),
      updatedAt: Date.now(),
    };
  }
  return readDraftMap()[threadKey] ?? null;
}

export function saveComposerDraftImmediate(threadKey: string, draft: ComposerDraftInput): void {
  const pending = pendingDraftWrites.get(threadKey);
  if (pending) {
    clearTimeout(pending.timer);
    pendingDraftWrites.delete(threadKey);
  }
  const map = readDraftMap();
  applyDraftEntry(map, threadKey, draft, Date.now());
  writeDraftMap(map);
}

export function scheduleComposerDraftSave(
  threadKey: string,
  draft: ComposerDraftInput,
  delayMs = COMPOSER_DRAFT_DEBOUNCE_MS
): void {
  const existing = pendingDraftWrites.get(threadKey);
  if (existing) clearTimeout(existing.timer);
  const timer = setTimeout(() => {
    pendingDraftWrites.delete(threadKey);
    const map = readDraftMap();
    applyDraftEntry(map, threadKey, draft, Date.now());
    writeDraftMap(map);
  }, delayMs);
  pendingDraftWrites.set(threadKey, { draft, timer });
}

export function flushComposerDraftSaves(): void {
  if (pendingDraftWrites.size === 0) return;
  const map = readDraftMap();
  const now = Date.now();
  for (const [threadKey, pending] of pendingDraftWrites.entries()) {
    clearTimeout(pending.timer);
    applyDraftEntry(map, threadKey, pending.draft, now);
  }
  pendingDraftWrites.clear();
  writeDraftMap(map);
}

export function clearComposerDraft(threadKey: string): void {
  saveComposerDraftImmediate(threadKey, { text: '', mode: null, autoApproveAll: false });
}

// --- Per-thread prompt history (up to MAX_HISTORY_PER_THREAD entries) ---

interface StoredHistoryBucket {
  entries: string[];
  updatedAt: number;
}

function readHistoryMap(): Record<string, StoredHistoryBucket> {
  const raw = readJsonRecord(COMPOSER_HISTORY_STORAGE_KEY);
  const out: Record<string, StoredHistoryBucket> = {};
  for (const [k, v] of Object.entries(raw)) {
    if (!k) continue;
    if (Array.isArray(v)) {
      const entries = v.filter((item): item is string => typeof item === 'string' && item.length > 0);
      if (entries.length > 0) {
        out[k] = { entries: entries.slice(-MAX_HISTORY_PER_THREAD), updatedAt: 0 };
      }
      continue;
    }
    if (!v || typeof v !== 'object') continue;
    const obj = v as Record<string, unknown>;
    if (!Array.isArray(obj.entries)) continue;
    const entries = obj.entries.filter(
      (item): item is string => typeof item === 'string' && item.length > 0
    );
    if (entries.length === 0) continue;
    out[k] = {
      entries: entries.slice(-MAX_HISTORY_PER_THREAD),
      updatedAt: typeof obj.updatedAt === 'number' && Number.isFinite(obj.updatedAt) ? obj.updatedAt : 0,
    };
  }
  return out;
}

function writeHistoryMap(map: Record<string, StoredHistoryBucket>): void {
  const entries = Object.entries(map);
  if (entries.length > MAX_HISTORY_THREADS) {
    entries.sort((a, b) => b[1].updatedAt - a[1].updatedAt);
    entries.length = MAX_HISTORY_THREADS;
  }
  writeJsonRecord(COMPOSER_HISTORY_STORAGE_KEY, Object.fromEntries(entries));
}

export function loadPromptHistory(threadKey: string): string[] {
  return readHistoryMap()[threadKey]?.entries ?? [];
}

export function appendPromptHistory(threadKey: string, rawPrompt: string): string[] {
  const prompt = rawPrompt.trim();
  if (!prompt) return loadPromptHistory(threadKey);
  const map = readHistoryMap();
  const prev = map[threadKey]?.entries ?? [];
  const next =
    prev[prev.length - 1] === prompt
      ? prev
      : [...prev, prompt].slice(-MAX_HISTORY_PER_THREAD);
  map[threadKey] = { entries: next, updatedAt: Date.now() };
  writeHistoryMap(map);
  return next;
}

export function clearPromptHistory(threadKey: string): void {
  const map = readHistoryMap();
  if (!(threadKey in map)) return;
  delete map[threadKey];
  writeHistoryMap(map);
}

export function isCaretOnFirstLine(
  text: string,
  selectionStart: number,
  selectionEnd: number
): boolean {
  if (selectionStart !== selectionEnd) return false;
  return !text.slice(0, selectionStart).includes('\n');
}

export function isCaretOnLastLine(
  text: string,
  selectionStart: number,
  selectionEnd: number
): boolean {
  if (selectionStart !== selectionEnd) return false;
  return !text.slice(selectionStart).includes('\n');
}

export function stepPromptHistory(
  state: PromptHistoryNavState,
  history: readonly string[],
  currentText: string,
  direction: 'up' | 'down'
): { state: PromptHistoryNavState; text: string } | null {
  if (history.length === 0) return null;
  if (direction === 'up') {
    const nextCursor = state.cursor < 0 ? 0 : Math.min(history.length - 1, state.cursor + 1);
    if (nextCursor === state.cursor) return null;
    const stashedDraft = state.cursor < 0 ? currentText : state.stashedDraft;
    const target = history[history.length - 1 - nextCursor];
    if (target === undefined) return null;
    return {
      state: { cursor: nextCursor, stashedDraft },
      text: target,
    };
  }
  if (state.cursor < 0) return null;
  if (state.cursor === 0) {
    return {
      state: { cursor: -1, stashedDraft: null },
      text: state.stashedDraft ?? '',
    };
  }
  const nextCursor = state.cursor - 1;
  const target = history[history.length - 1 - nextCursor];
  if (target === undefined) return null;
  return {
    state: { cursor: nextCursor, stashedDraft: state.stashedDraft },
    text: target,
  };
}

// --- Persisted per-thread local queue helpers ---

export function loadPersistedQueues(): Record<string, LocalQueuedPrompt[]> {
  const raw = readJsonRecord(COMPOSER_QUEUE_STORAGE_KEY);
  const out: Record<string, LocalQueuedPrompt[]> = {};
  for (const [k, v] of Object.entries(raw)) {
    if (!k || !Array.isArray(v)) continue;
    const items: LocalQueuedPrompt[] = [];
    for (const entry of v) {
      if (!entry || typeof entry !== 'object' || Array.isArray(entry)) continue;
      const obj = entry as Record<string, unknown>;
      const queueId = typeof obj.queue_id === 'string' ? obj.queue_id.trim() : '';
      const sessionId = typeof obj.session_id === 'string' ? obj.session_id.trim() : '';
      const text = typeof obj.text === 'string' ? obj.text : '';
      if (!queueId || !sessionId || !text.trim()) continue;
      items.push({
        queue_id: queueId,
        session_id: sessionId,
        text: text.slice(0, MAX_DRAFT_TEXT_LENGTH),
        attachments: Array.isArray(obj.attachments)
          ? (obj.attachments as LocalQueuedPrompt['attachments'])
          : [],
        position: items.length + 1,
        created_at:
          typeof obj.created_at === 'string' && obj.created_at
            ? obj.created_at
            : new Date(0).toISOString(),
        local: true,
      });
      if (items.length >= MAX_QUEUED_PER_THREAD) break;
    }
    if (items.length > 0) {
      out[k] = items;
    }
  }
  return out;
}

export function savePersistedQueues(map: Record<string, LocalQueuedPrompt[]>): void {
  const nonEmpty: [string, LocalQueuedPrompt[]][] = [];
  for (const [k, list] of Object.entries(map)) {
    if (!k || list.length === 0) continue;
    nonEmpty.push([
      k,
      list.slice(0, MAX_QUEUED_PER_THREAD).map((item, idx) => ({
        ...item,
        position: idx + 1,
        local: true,
      })),
    ]);
  }
  if (nonEmpty.length > MAX_QUEUED_THREADS) {
    nonEmpty.sort((a, b) => {
      const aTs = a[1][a[1].length - 1]?.created_at ?? '';
      const bTs = b[1][b[1].length - 1]?.created_at ?? '';
      return bTs.localeCompare(aTs);
    });
    nonEmpty.length = MAX_QUEUED_THREADS;
  }
  writeJsonRecord(COMPOSER_QUEUE_STORAGE_KEY, Object.fromEntries(nonEmpty));
}

export function reorderQueueList<T>(
  items: readonly T[],
  fromIndex: number,
  toIndex: number
): T[] {
  if (
    fromIndex === toIndex ||
    fromIndex < 0 ||
    toIndex < 0 ||
    fromIndex >= items.length ||
    toIndex >= items.length
  ) {
    return items.slice();
  }
  const next = items.slice();
  const [moved] = next.splice(fromIndex, 1);
  next.splice(toIndex, 0, moved);
  return next;
}

/**
 * Merges an interrupted queued-item edit with the pre-edit draft without dropping or duplicating text.
 */
export function withPreEditDraft(editedText: string, preEditDraft: string): string {
  const editedTrim = editedText.trim();
  const preTrim = preEditDraft.trim();
  if (!preTrim) return editedText;
  if (!editedTrim) return preEditDraft;
  if (editedTrim === preTrim) return editedText;
  return `${editedText}\n\n${preEditDraft}`;
}

export function computeAutoDrainDelayMs(attempt: number): number {
  return AUTO_DRAIN_BASE_BACKOFF_MS * Math.max(1, Math.floor(attempt));
}
