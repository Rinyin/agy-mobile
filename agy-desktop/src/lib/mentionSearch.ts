import { useEffect, useRef, useState } from 'react';
import type { IndexedFile, ProjectFilesResponse, SlashCommandItem } from '../types/models';
import {
  detectMentionTrigger,
  detectSlashTrigger,
  filterSlashCommands,
  type MentionTrigger,
  type SlashTrigger,
} from '../utils/mentionFilter';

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

// --- Deterministic fuzzy matcher with character highlight indices ---
// Note: kept self-contained in Wave 1 so fe-composer and fe-palette stay strictly disjoint;
// can optionally reuse `src/lib/fuzzy.ts` post-merge.

export type MentionFuzzyBand = 'exact' | 'prefix' | 'substring' | 'fuzzy' | 'secondary';

const BAND_ORDER: Record<MentionFuzzyBand, number> = {
  exact: 0,
  prefix: 1,
  substring: 2,
  fuzzy: 3,
  secondary: 4,
};

export interface RankedMentionFile extends IndexedFile {
  matches: number[];
  nameMatches: number[];
  dirMatches: number[];
  band: MentionFuzzyBand;
  score: number;
}

function isBoundary(s: string, i: number): boolean {
  if (i === 0) return true;
  const prev = s[i - 1] ?? '';
  const curr = s[i] ?? '';
  if (/[\s/\\_.-]/.test(prev)) return true;
  return prev >= 'a' && prev <= 'z' && curr >= 'A' && curr <= 'Z';
}

function matchWithIndices(
  rawQuery: string,
  rawTarget: string
): { band: MentionFuzzyBand; score: number; matches: number[] } | null {
  const q = rawQuery.trim().toLowerCase();
  const t = rawTarget.toLowerCase();
  if (!q || !t) return null;

  if (t === q) {
    return {
      band: 'exact',
      score: 1,
      matches: Array.from({ length: q.length }, (_, i) => i),
    };
  }
  if (t.startsWith(q)) {
    return {
      band: 'prefix',
      score: 0.5 + q.length / (2 * t.length),
      matches: Array.from({ length: q.length }, (_, i) => i),
    };
  }
  const subIdx = t.indexOf(q);
  if (subIdx !== -1) {
    return {
      band: 'substring',
      score: Math.min(1, 0.5 + q.length / (2 * t.length) + (isBoundary(rawTarget, subIdx) ? 0.1 : 0)),
      matches: Array.from({ length: q.length }, (_, i) => subIdx + i),
    };
  }

  let cur = 0;
  let prev = -1;
  let boundaries = 0;
  let consecutive = 0;
  let gap = 0;
  const matches: number[] = [];
  for (const ch of q) {
    const idx = t.indexOf(ch, cur);
    if (idx === -1) return null;
    matches.push(idx);
    if (isBoundary(rawTarget, idx)) boundaries += 1;
    if (prev !== -1) {
      const dist = idx - prev - 1;
      if (dist === 0) consecutive += 1;
      gap += dist;
    }
    prev = idx;
    cur = idx + 1;
  }
  const score =
    0.35 +
    (boundaries / q.length) * 0.45 +
    (q.length === 1 ? 0 : consecutive / (q.length - 1)) * 0.25 -
    (gap / t.length) * 0.1 -
    ((t.length - q.length) / t.length) * 0.1;
  return { band: 'fuzzy', score: Math.max(0, Math.min(1, score)), matches };
}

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
      band: 'secondary',
      score: 0,
    }));
  }

  const ranked: RankedMentionFile[] = [];
  const queryHasSlash = query.includes('/');

  for (const file of files) {
    const nameOffset = file.dir.length > 0 ? file.dir.length + 1 : 0;
    const baseHit = !queryHasSlash ? matchWithIndices(query, file.name) : null;
    const pathHit = matchWithIndices(query, file.path);
    if (!baseHit && !pathHit) continue;

    if (baseHit && (!pathHit || BAND_ORDER[baseHit.band] <= BAND_ORDER[pathHit.band])) {
      const shifted = baseHit.matches.map((i) => i + nameOffset);
      ranked.push({
        ...file,
        matches: shifted,
        dirMatches: [],
        nameMatches: baseHit.matches,
        band: baseHit.band,
        score: baseHit.score + 0.08,
      });
    } else if (pathHit) {
      const { dirMatches, nameMatches } = splitPathMatches(file.dir, pathHit.matches);
      ranked.push({
        ...file,
        matches: pathHit.matches,
        dirMatches,
        nameMatches,
        band: pathHit.band === 'fuzzy' ? 'secondary' : pathHit.band,
        score: pathHit.score,
      });
    }
  }

  ranked.sort(
    (a, b) =>
      BAND_ORDER[a.band] - BAND_ORDER[b.band] ||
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
