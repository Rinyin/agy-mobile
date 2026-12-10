import { useEffect, useRef, useState } from 'react';
import type {
  ContextUsage,
  IndexedFile,
  ProjectFilesResponse,
  SlashCommandItem,
} from '../types/models';
import {
  detectMentionTrigger,
  detectSlashTrigger,
  filterSlashCommands,
  type MentionTrigger,
  type SlashTrigger,
} from '../utils/mentionFilter';
import { fuzzyMatch, type FuzzyBand } from './fuzzy';

/**
 * Debounced, stale-guarded `@` mention search machine and prompt reference formatting.
 * - Stale-result guard & retained-rows state machine adapted from anomalyco/opencode
 *   (`packages/app/src/composer/editor/mention-search-machine.ts` @ 8bffead6, MIT).
 * - Reference quoting & chip labels adapted from NousResearch/hermes-agent
 *   (`apps/desktop/src/components/assistant-ui/directive-text.tsx` @ 2c696ead, MIT).
 * - 5-band fuzzy scoring adapted from generalaction/emdash
 *   (`apps/emdash-desktop/src/core/primitives/palette/api/fuzzy-match.ts` @ ba9adf09, Apache-2.0).
 * - Withheld `/logout` slash command rule adapted from stablyai/orca
 *   (`src/main/acp/acp-dialects/antigravity-dialect.ts` @ 66c1dc41, MIT).
 */

export { detectMentionTrigger, detectSlashTrigger, type MentionTrigger, type SlashTrigger };

export const MENTION_FILE_DEBOUNCE_MS = 150;
export const MENTION_SEARCH_TIMEOUT_MS = 10_000;
export const MENTION_RESULT_LIMIT = 40;
export const MENTION_REMOTE_LIMIT = 200;

export const WITHHELD_SLASH_COMMANDS: ReadonlySet<string> = new Set(['logout']);

export const HIGH_CONTEXT_USAGE_PERCENT = 80;
export const DIFF_CONTEXT_MAX_CHARS = 12_000;
export const DIFF_CONTEXT_MAX_LINES = 300;

export type VirtualMentionKind = 'diff' | 'staged';

export interface VirtualMentionOption {
  kind: VirtualMentionKind;
  trigger: string;
  label: string;
  description: string;
}

export const VIRTUAL_MENTION_OPTIONS: readonly VirtualMentionOption[] = [
  {
    kind: 'diff',
    trigger: 'diff',
    label: '@diff',
    description: '插入当前工作区未暂存变更',
  },
  {
    kind: 'staged',
    trigger: 'staged',
    label: '@staged',
    description: '插入当前已暂存 (staged) 变更',
  },
];

export function filterVirtualMentions(query: string): VirtualMentionOption[] {
  const q = query.trim().toLowerCase();
  if (!q) return [...VIRTUAL_MENTION_OPTIONS];
  return VIRTUAL_MENTION_OPTIONS.filter(
    (opt) => opt.trigger.startsWith(q) || fuzzyMatch(q, opt.trigger) !== null
  );
}

export interface FormattedDiffContext {
  block: string;
  truncated: boolean;
  omittedChars: number;
  omittedLines: number;
}

function sliceUtf16Safe(input: string, maxUnits: number): string {
  if (input.length <= maxUnits) return input;
  let end = maxUnits;
  if (end > 0) {
    const code = input.charCodeAt(end - 1);
    if (code >= 0xd800 && code <= 0xdbff) end -= 1;
  }
  return input.slice(0, end);
}

/**
 * Formats a `.gemini`-filtered unified diff into a fenced Markdown context block,
 * capping lines and characters to keep composer edits responsive.
 */
export function formatDiffContextBlock(
  kind: VirtualMentionKind,
  rawDiff: string,
  opts?: { maxChars?: number; maxLines?: number; bridgeTruncated?: boolean }
): FormattedDiffContext | null {
  const normalized = rawDiff.replace(/\r\n/g, '\n').trimEnd();
  if (!normalized.trim()) return null;

  const maxChars = opts?.maxChars ?? DIFF_CONTEXT_MAX_CHARS;
  const maxLines = opts?.maxLines ?? DIFF_CONTEXT_MAX_LINES;
  const allLines = normalized.split('\n');
  let body = normalized;
  let omittedLines = 0;

  if (allLines.length > maxLines) {
    body = allLines.slice(0, maxLines).join('\n');
    omittedLines = allLines.length - maxLines;
  }

  if (body.length > maxChars) {
    body = sliceUtf16Safe(body, maxChars);
    const keptLines = body.split('\n').length;
    omittedLines = Math.max(0, allLines.length - keptLines);
  }

  const omittedChars = Math.max(0, normalized.length - body.length);
  const truncated = omittedChars > 0 || omittedLines > 0 || Boolean(opts?.bridgeTruncated);
  const noteParts: string[] = [];
  if (omittedChars > 0) noteParts.push(`${omittedChars} more chars`);
  if (omittedLines > 0) noteParts.push(`${omittedLines} more lines`);
  if (noteParts.length === 0 && opts?.bridgeTruncated) noteParts.push('bridge limit reached');
  const note = truncated ? `\n... (truncated, ${noteParts.join(', ')})` : '';
  const fence = body.includes('```') ? '````' : '```';

  return {
    block: `${fence}diff ${kind === 'staged' ? 'staged' : 'working-tree'}\n${body}${note}\n${fence}\n`,
    truncated,
    omittedChars,
    omittedLines,
  };
}

export function isCompactSlashPrompt(text: string): boolean {
  return /^\/compact(?:\s|$)/i.test(text.trim());
}

/** Stable snapshot fingerprint for Orca-style post-`/compact` stale usage tracking (MIT). */
export function contextUsageFingerprint(
  usage: Pick<ContextUsage, 'used_tokens' | 'context_window_size' | 'usage_percent'> | null | undefined
): string | null {
  if (!usage) return null;
  return `${usage.used_tokens}:${usage.context_window_size}:${Math.round(usage.usage_percent * 10)}`;
}

export function isBlockedLogoutPrompt(text: string): boolean {
  return /^\/logout(?:\s|$)/i.test(text.trim());
}

/**
 * Suppresses the slash menu for multi-segment filesystem paths such as `/etc/hosts`.
 */
export function detectActiveSlashTrigger(text: string, cursorPos: number): SlashTrigger | null {
  const trigger = detectSlashTrigger(text, cursorPos);
  if (!trigger || trigger.query.includes('/')) return null;
  return trigger;
}

export function filterVisibleSlashCommands(
  liveCommands: SlashCommandItem[],
  query: string
): SlashCommandItem[] {
  return filterSlashCommands(liveCommands, query).filter(
    (cmd) => !WITHHELD_SLASH_COMMANDS.has(cmd.name.toLowerCase())
  );
}

export function triggerDismissKey(
  kind: 'slash' | 'mention',
  startIndex: number,
  query: string
): string {
  return `${kind}:${startIndex}:${query}`;
}

// --- Hermes reference quoting & display label helpers ---

export function needsRefQuoting(value: string): boolean {
  return /[\s()[\]{}<>"'`]/.test(value);
}

export function formatRefValue(value: string): string {
  if (!needsRefQuoting(value)) return value;
  if (!value.includes('`')) return `\`${value}\``;
  if (!value.includes('"')) return `"${value}"`;
  if (!value.includes("'")) return `'${value}'`;
  return value;
}

export function refChipLabel(type: string, id: string): string {
  if (type === 'url') {
    try {
      const { hostname, pathname, search } = new URL(id);
      return `${hostname.replace(/^www\./i, '')}${`${pathname}${search}`.replace(/\/$/, '')}` || id;
    } catch {
      return id;
    }
  }
  return id.replace(/^\.\//, '') || id;
}

export function formatMentionInsertion(path: string): string {
  return `@${formatRefValue(refChipLabel('file', path))} `;
}

export function toIndexedFile(rawPath: string): IndexedFile {
  const normalized = rawPath.replace(/\\/g, '/').replace(/^\.\//, '');
  const slashIdx = normalized.lastIndexOf('/');
  return {
    path: normalized,
    name: slashIdx >= 0 ? normalized.slice(slashIdx + 1) : normalized,
    dir: slashIdx >= 0 ? normalized.slice(0, slashIdx) : '',
  };
}

// --- Shared 5-band fuzzy matcher (`src/lib/fuzzy.ts`) with dir/name split indices ---

export type MentionFuzzyBand = FuzzyBand;

export interface RankedMentionFile extends IndexedFile {
  matches: number[];
  nameMatches: number[];
  dirMatches: number[];
  band: MentionFuzzyBand;
  score: number;
}

const BASENAME_MATCH_BONUS = 600;

function splitPathMatches(
  dir: string,
  matches: readonly number[]
): { dirMatches: number[]; nameMatches: number[] } {
  const dirMatches: number[] = [];
  const nameMatches: number[] = [];
  const nameOffset = dir.length > 0 ? dir.length + 1 : 0;
  for (const idx of matches) {
    if (idx < dir.length) {
      dirMatches.push(idx);
    } else if (idx >= nameOffset) {
      nameMatches.push(idx - nameOffset);
    }
  }
  return { dirMatches, nameMatches };
}

export function rankMentionFiles(
  files: readonly IndexedFile[],
  rawQuery: string,
  limit = MENTION_RESULT_LIMIT
): RankedMentionFile[] {
  const query = rawQuery.trim();
  if (!query) {
    return files.slice(0, limit).map((f) => ({
      ...f,
      matches: [],
      nameMatches: [],
      dirMatches: [],
      band: 'subsequence',
      score: 0,
    }));
  }

  const ranked: RankedMentionFile[] = [];
  const queryHasSlash = query.includes('/');

  for (const file of files) {
    const nameOffset = file.dir.length > 0 ? file.dir.length + 1 : 0;
    const baseHit = !queryHasSlash ? fuzzyMatch(query, file.name) : null;
    const pathHit = fuzzyMatch(query, file.path);
    if (!baseHit && !pathHit) continue;

    if (baseHit && (!pathHit || baseHit.score + BASENAME_MATCH_BONUS >= pathHit.score)) {
      ranked.push({
        ...file,
        matches: baseHit.matches.map((i) => i + nameOffset),
        dirMatches: [],
        nameMatches: baseHit.matches,
        band: baseHit.band,
        score: baseHit.score + BASENAME_MATCH_BONUS,
      });
    } else if (pathHit) {
      const { dirMatches, nameMatches } = splitPathMatches(file.dir, pathHit.matches);
      ranked.push({
        ...file,
        matches: pathHit.matches,
        dirMatches,
        nameMatches,
        band: pathHit.band,
        score: pathHit.score,
      });
    }
  }

  ranked.sort(
    (a, b) =>
      b.score - a.score ||
      a.path.length - b.path.length ||
      a.path.localeCompare(b.path)
  );
  return ranked.slice(0, limit);
}

export function splitHighlightRuns(
  text: string,
  indices: readonly number[]
): { text: string; matched: boolean }[] {
  if (!text) return [];
  if (indices.length === 0) return [{ text, matched: false }];
  const set = new Set(indices);
  const runs: { text: string; matched: boolean }[] = [];
  let runStart = 0;
  let runMatched = set.has(0);
  for (let i = 1; i < text.length; i += 1) {
    const matched = set.has(i);
    if (matched !== runMatched) {
      runs.push({ text: text.slice(runStart, i), matched: runMatched });
      runStart = i;
      runMatched = matched;
    }
  }
  runs.push({ text: text.slice(runStart), matched: runMatched });
  return runs;
}

// --- Pure OpenCode-style debounced & stale-guarded search state machine ---

export type MentionFileSearchState<T> =
  | { status: 'idle'; attempt: number }
  | {
      status: 'debouncing' | 'loading';
      attempt: number;
      activeQuery: string;
      settledQuery?: string;
      items: readonly T[];
      truncated: boolean;
      error: string | null;
    }
  | {
      status: 'settled';
      attempt: number;
      settledQuery: string;
      items: readonly T[];
      truncated: boolean;
      error: string | null;
    };

export type MentionFileSearchAction<T> =
  | { type: 'query'; query: string; debounceMs?: number; timeoutMs?: number }
  | { type: 'debounce_fired'; attempt: number; query: string; timeoutMs?: number }
  | { type: 'resolved'; attempt: number; query: string; items: readonly T[]; truncated?: boolean }
  | { type: 'failed'; attempt: number; query: string; error: string }
  | { type: 'close' };

export type MentionFileSearchEffect =
  | { type: 'abort'; attempt: number }
  | { type: 'schedule_debounce'; attempt: number; query: string; delayMs: number }
  | { type: 'fetch'; attempt: number; query: string; timeoutMs: number };

export function createInitialMentionSearchState<T>(): MentionFileSearchState<T> {
  return { status: 'idle', attempt: 0 };
}

export function selectMentionFiles<T>(state: MentionFileSearchState<T>): readonly T[] {
  return state.status !== 'idle' ? state.items : [];
}

export function isMentionFileStale<T>(
  state: MentionFileSearchState<T>,
  activeQuery: string
): boolean {
  return state.status === 'idle' || state.settledQuery !== activeQuery;
}

export function mentionSearchReducer<T>(
  state: MentionFileSearchState<T>,
  action: MentionFileSearchAction<T>
): { state: MentionFileSearchState<T>; effects: MentionFileSearchEffect[] } {
  switch (action.type) {
    case 'close': {
      if (state.status === 'idle') return { state, effects: [] };
      const effects: MentionFileSearchEffect[] =
        state.status === 'debouncing' || state.status === 'loading'
          ? [{ type: 'abort', attempt: state.attempt }]
          : [];
      return { state: { status: 'idle', attempt: state.attempt + 1 }, effects };
    }
    case 'query': {
      const debounceMs = action.debounceMs ?? MENTION_FILE_DEBOUNCE_MS;
      if (state.status === 'settled' && state.settledQuery === action.query && !state.error) {
        return { state, effects: [] };
      }
      if (
        (state.status === 'debouncing' || state.status === 'loading') &&
        state.activeQuery === action.query
      ) {
        return { state, effects: [] };
      }
      const nextAttempt = state.attempt + 1;
      const effects: MentionFileSearchEffect[] = [];
      if (state.status === 'debouncing' || state.status === 'loading') {
        effects.push({ type: 'abort', attempt: state.attempt });
      }
      const retainedItems = state.status !== 'idle' ? state.items : [];
      const retainedQuery = state.status !== 'idle' ? state.settledQuery : undefined;
      const retainedTruncated = state.status !== 'idle' ? state.truncated : false;
      effects.push({
        type: 'schedule_debounce',
        attempt: nextAttempt,
        query: action.query,
        delayMs: debounceMs,
      });
      return {
        state: {
          status: 'debouncing',
          attempt: nextAttempt,
          activeQuery: action.query,
          settledQuery: retainedQuery,
          items: retainedItems,
          truncated: retainedTruncated,
          error: null,
        },
        effects,
      };
    }
    case 'debounce_fired': {
      if (state.status !== 'debouncing' || state.attempt !== action.attempt) {
        return { state, effects: [] };
      }
      return {
        state: {
          ...state,
          status: 'loading',
        },
        effects: [
          {
            type: 'fetch',
            attempt: action.attempt,
            query: action.query,
            timeoutMs: action.timeoutMs ?? MENTION_SEARCH_TIMEOUT_MS,
          },
        ],
      };
    }
    case 'resolved': {
      if (state.status !== 'loading' || state.attempt !== action.attempt) {
        return { state, effects: [] };
      }
      return {
        state: {
          status: 'settled',
          attempt: action.attempt,
          settledQuery: action.query,
          items: action.items,
          truncated: Boolean(action.truncated),
          error: null,
        },
        effects: [],
      };
    }
    case 'failed': {
      if (state.status !== 'loading' || state.attempt !== action.attempt) {
        return { state, effects: [] };
      }
      return {
        state: {
          status: 'settled',
          attempt: action.attempt,
          settledQuery: action.query,
          items: [],
          truncated: false,
          error: action.error,
        },
        effects: [],
      };
    }
  }
}

export interface UseMentionFileSearchOptions {
  active: boolean;
  query: string;
  scopeKey: string;
  searchFiles: (
    query: string,
    opts?: { signal?: AbortSignal; limit?: number }
  ) => Promise<ProjectFilesResponse | null>;
  debounceMs?: number;
  limit?: number;
}

export function useMentionFileSearch({
  active,
  query,
  scopeKey,
  searchFiles,
  debounceMs = MENTION_FILE_DEBOUNCE_MS,
  limit = MENTION_RESULT_LIMIT,
}: UseMentionFileSearchOptions) {
  const [state, setState] = useState<MentionFileSearchState<RankedMentionFile>>(() =>
    createInitialMentionSearchState<RankedMentionFile>()
  );
  const stateRef = useRef(state);
  const debounceTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const abortRef = useRef<{ attempt: number; controller: AbortController } | null>(null);
  const searchFilesRef = useRef(searchFiles);
  searchFilesRef.current = searchFiles;
  const prevScopeRef = useRef(scopeKey);

  const cancelPending = () => {
    if (debounceTimerRef.current !== null) {
      clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
    if (abortRef.current) {
      abortRef.current.controller.abort();
      abortRef.current = null;
    }
  };

  const dispatchRef = useRef<(action: MentionFileSearchAction<RankedMentionFile>) => void>(() => {});
  dispatchRef.current = (action) => {
    const { state: nextState, effects } = mentionSearchReducer(stateRef.current, action);
    if (nextState !== stateRef.current) {
      stateRef.current = nextState;
      setState(nextState);
    }
    for (const effect of effects) {
      if (effect.type === 'abort') {
        cancelPending();
      } else if (effect.type === 'schedule_debounce') {
        if (debounceTimerRef.current !== null) clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = setTimeout(() => {
          debounceTimerRef.current = null;
          dispatchRef.current({
            type: 'debounce_fired',
            attempt: effect.attempt,
            query: effect.query,
          });
        }, effect.delayMs);
      } else if (effect.type === 'fetch') {
        const controller = new AbortController();
        abortRef.current = { attempt: effect.attempt, controller };
        let timedOut = false;
        const timeoutId = setTimeout(() => {
          timedOut = true;
          if (abortRef.current?.attempt === effect.attempt) abortRef.current = null;
          controller.abort();
          dispatchRef.current({
            type: 'failed',
            attempt: effect.attempt,
            query: effect.query,
            error: '文件搜索超时',
          });
        }, effect.timeoutMs);

        void searchFilesRef
          .current(effect.query, { signal: controller.signal, limit: MENTION_REMOTE_LIMIT })
          .then((res) => {
            clearTimeout(timeoutId);
            if (abortRef.current?.attempt === effect.attempt) abortRef.current = null;
            if (controller.signal.aborted) {
              if (timedOut) {
                dispatchRef.current({
                  type: 'failed',
                  attempt: effect.attempt,
                  query: effect.query,
                  error: '文件搜索超时',
                });
              }
              return;
            }
            const files = res?.files ?? [];
            dispatchRef.current({
              type: 'resolved',
              attempt: effect.attempt,
              query: effect.query,
              items: rankMentionFiles(files, effect.query, limit),
              truncated: Boolean(res?.truncated),
            });
          })
          .catch((err: unknown) => {
            clearTimeout(timeoutId);
            if (abortRef.current?.attempt === effect.attempt) abortRef.current = null;
            if (controller.signal.aborted && !timedOut) return;
            const message = timedOut
              ? '文件搜索超时'
              : err instanceof Error && err.message
                ? err.message
                : '文件搜索失败';
            dispatchRef.current({
              type: 'failed',
              attempt: effect.attempt,
              query: effect.query,
              error: message,
            });
          });
      }
    }
  };

  useEffect(() => {
    if (prevScopeRef.current !== scopeKey) {
      prevScopeRef.current = scopeKey;
      dispatchRef.current({ type: 'close' });
    }
    if (!active) {
      dispatchRef.current({ type: 'close' });
      return;
    }
    dispatchRef.current({ type: 'query', query, debounceMs });
  }, [active, query, scopeKey, debounceMs]);

  useEffect(() => cancelPending, []);

  return {
    state,
    items: selectMentionFiles(state),
    isStale: active ? isMentionFileStale(state, query) : false,
    isSearching: state.status === 'debouncing' || state.status === 'loading',
    error: state.status !== 'idle' ? state.error : null,
    truncated: state.status !== 'idle' ? state.truncated : false,
  };
}
