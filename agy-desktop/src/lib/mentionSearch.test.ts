import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { IndexedFile, ProjectFilesResponse } from '../types/models';
import {
  MENTION_FILE_DEBOUNCE_MS,
  MENTION_SEARCH_TIMEOUT_MS,
  createInitialMentionSearchState,
  detectActiveSlashTrigger,
  filterVisibleSlashCommands,
  formatMentionInsertion,
  formatRefValue,
  isBlockedLogoutPrompt,
  isMentionFileStale,
  mentionSearchReducer,
  rankMentionFiles,
  refChipLabel,
  selectMentionFiles,
  splitHighlightRuns,
  triggerDismissKey,
  useMentionFileSearch,
} from './mentionSearch';

const SAMPLE_FILES: IndexedFile[] = [
  { path: 'src/components/Composer.tsx', name: 'Composer.tsx', dir: 'src/components' },
  { path: 'src/lib/composerDraftStore.ts', name: 'composerDraftStore.ts', dir: 'src/lib' },
  { path: 'docs/my design notes.md', name: 'my design notes.md', dir: 'docs' },
  { path: 'tests/index.ts', name: 'index.ts', dir: 'tests' },
  { path: 'src/index.ts', name: 'index.ts', dir: 'src' },
];

describe('mentionSearch reducer & stale-pick guard', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('retains prior settled items during debounce/loading and flags results stale until settled', () => {
    const s0 = createInitialMentionSearchState<string>();
    expect(isMentionFileStale(s0, 'comp')).toBe(true);

    const t1 = mentionSearchReducer(s0, { type: 'query', query: 'comp' });
    expect(t1.state.status).toBe('debouncing');
    expect(t1.effects).toEqual([
      { type: 'schedule_debounce', attempt: 1, query: 'comp', delayMs: MENTION_FILE_DEBOUNCE_MS },
    ]);

    const t2 = mentionSearchReducer(t1.state, { type: 'debounce_fired', attempt: 1, query: 'comp' });
    expect(t2.state.status).toBe('loading');
    expect(isMentionFileStale(t2.state, 'comp')).toBe(true);

    const t3 = mentionSearchReducer(t2.state, {
      type: 'resolved',
      attempt: 1,
      query: 'comp',
      items: ['Composer.tsx', 'composerDraftStore.ts'],
    });
    expect(isMentionFileStale(t3.state, 'comp')).toBe(false);
    expect(selectMentionFiles(t3.state)).toEqual(['Composer.tsx', 'composerDraftStore.ts']);

    // Typing next query keeps previous rows displayed while marking query stale
    const t4 = mentionSearchReducer(t3.state, { type: 'query', query: 'draft' });
    expect(selectMentionFiles(t4.state)).toEqual(['Composer.tsx', 'composerDraftStore.ts']);
    expect(isMentionFileStale(t4.state, 'draft')).toBe(true);

    const t5 = mentionSearchReducer(t4.state, { type: 'debounce_fired', attempt: 2, query: 'draft' });
    // Late response for attempt 1 must be discarded
    const staleResolve = mentionSearchReducer(t5.state, {
      type: 'resolved',
      attempt: 1,
      query: 'comp',
      items: ['WRONG.tsx'],
    });
    expect(staleResolve.state).toBe(t5.state);

    const t6 = mentionSearchReducer(t5.state, {
      type: 'resolved',
      attempt: 2,
      query: 'draft',
      items: ['composerDraftStore.ts'],
    });
    expect(isMentionFileStale(t6.state, 'draft')).toBe(false);
    expect(selectMentionFiles(t6.state)).toEqual(['composerDraftStore.ts']);
  });

  it('clears prior items and exposes inline error when active attempt fails', () => {
    const s1 = mentionSearchReducer(createInitialMentionSearchState<string>(), {
      type: 'query',
      query: 'a',
    }).state;
    const s2 = mentionSearchReducer(s1, { type: 'debounce_fired', attempt: 1, query: 'a' }).state;
    const s3 = mentionSearchReducer(s2, {
      type: 'failed',
      attempt: 1,
      query: 'a',
      error: 'server error',
    }).state;
    expect(selectMentionFiles(s3)).toEqual([]);
    expect(isMentionFileStale(s3, 'a')).toBe(false);
    expect(s3.status === 'settled' && s3.error).toBe('server error');
  });

  it('debounces hook queries, holds previous rows during in-flight requests, and surfaces timeouts', async () => {
    vi.useFakeTimers();
    let resolveFirst!: (res: ProjectFilesResponse) => void;
    let resolveSecond!: (res: ProjectFilesResponse) => void;
    const searchFiles = vi
      .fn<
        (q: string, opts?: { signal?: AbortSignal; limit?: number }) => Promise<ProjectFilesResponse | null>
      >()
      .mockImplementationOnce(() => new Promise((r) => { resolveFirst = r; }))
      .mockImplementationOnce(() => new Promise((r) => { resolveSecond = r; }))
      .mockImplementationOnce(() => new Promise(() => {}));

    const { result, rerender } = renderHook(
      ({ active, query }) =>
        useMentionFileSearch({ active, query, scopeKey: 'local::proj_1', searchFiles }),
      { initialProps: { active: true, query: 'com' } }
    );

    rerender({ active: true, query: 'comp' });
    await act(async () => {
      vi.advanceTimersByTime(MENTION_FILE_DEBOUNCE_MS - 10);
    });
    expect(searchFiles).not.toHaveBeenCalled();

    await act(async () => {
      vi.advanceTimersByTime(10);
    });
    expect(searchFiles).toHaveBeenCalledTimes(1);
    expect(searchFiles.mock.calls[0][0]).toBe('comp');
    expect(result.current.isStale).toBe(true);

    await act(async () => {
      resolveFirst({ project_id: 'proj_1', path: '', files: SAMPLE_FILES, total: 5, truncated: false });
      await Promise.resolve();
    });
    expect(result.current.isStale).toBe(false);
    expect(result.current.items.map((i) => i.name)).toEqual(['Composer.tsx', 'composerDraftStore.ts']);

    // Next query holds previous rows while debouncing and loading
    rerender({ active: true, query: 'draft' });
    expect(result.current.isStale).toBe(true);
    expect(result.current.items.map((i) => i.name)).toEqual(['Composer.tsx', 'composerDraftStore.ts']);

    await act(async () => {
      vi.advanceTimersByTime(MENTION_FILE_DEBOUNCE_MS);
    });
    expect(searchFiles).toHaveBeenCalledTimes(2);
    expect(result.current.isStale).toBe(true);

    await act(async () => {
      resolveSecond({ project_id: 'proj_1', path: '', files: SAMPLE_FILES, total: 5, truncated: false });
      await Promise.resolve();
    });
    expect(result.current.isStale).toBe(false);
    expect(result.current.items.map((i) => i.name)).toEqual(['composerDraftStore.ts']);

    // Third query triggers timeout cleanly
    rerender({ active: true, query: 'hang' });
    await act(async () => {
      vi.advanceTimersByTime(MENTION_FILE_DEBOUNCE_MS + MENTION_SEARCH_TIMEOUT_MS);
      await Promise.resolve();
    });
    expect(result.current.error).toBe('文件搜索超时');
    expect(result.current.items).toEqual([]);
  });
});

describe('mention ranking, reference formatting, and Orca slash hygiene', () => {
  it('ranks basename & camelCase fuzzy matches with highlight indices split across dir and name', () => {
    const ranked = rankMentionFiles(SAMPLE_FILES, 'cds');
    expect(ranked[0]?.path).toBe('src/lib/composerDraftStore.ts');
    expect(ranked[0]?.dirMatches).toEqual([]);
    const runs = splitHighlightRuns(ranked[0].name, ranked[0].nameMatches);
    expect(runs.filter((r) => r.matched).map((r) => r.text.toLowerCase()).join('')).toBe('cds');
  });

  it('quotes whitespace/special paths cleanly and preserves parent directories in chip labels', () => {
    expect(formatRefValue('src/App.tsx')).toBe('src/App.tsx');
    expect(formatRefValue('docs/my design notes.md')).toBe('`docs/my design notes.md`');
    expect(formatRefValue('docs/a`b.md')).toBe('"docs/a`b.md"');
    expect(formatMentionInsertion('./docs/my design notes.md')).toBe('@`docs/my design notes.md` ');
    expect(refChipLabel('file', './tests/index.ts')).toBe('tests/index.ts');
    expect(triggerDismissKey('mention', 4, 'app')).not.toBe(triggerDismissKey('mention', 8, 'app'));
  });

  it('withholds /logout from slash suggestions, blocks /logout prompts, and ignores POSIX paths like /etc/hosts', () => {
    const visible = filterVisibleSlashCommands(
      [
        { name: 'logout', description: 'Sign out', source: 'session' },
        { name: 'usage', description: 'Show usage', source: 'session' },
      ],
      ''
    );
    expect(visible.some((c) => c.name === 'logout')).toBe(false);
    expect(visible.some((c) => c.name === 'usage')).toBe(true);

    expect(isBlockedLogoutPrompt('/logout')).toBe(true);
    expect(isBlockedLogoutPrompt('  /LOGOUT now ')).toBe(true);
    expect(isBlockedLogoutPrompt('/logout-help')).toBe(false);

    expect(detectActiveSlashTrigger('/compact', 8)).toEqual({
      query: 'compact',
      startIndex: 0,
      endIndex: 8,
    });
    expect(detectActiveSlashTrigger('/etc/hosts', 10)).toBeNull();
  });
});
