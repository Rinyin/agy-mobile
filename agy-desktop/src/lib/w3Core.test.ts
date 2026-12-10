import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import {
  DEFAULT_PROMPT_SNIPPETS,
  PROMPT_SNIPPETS_STORAGE_KEY,
  deletePromptSnippet,
  expandPromptSnippet,
  loadPromptSnippets,
  normalizeSnippetTrigger,
  resetPromptSnippets,
  upsertPromptSnippet,
} from './promptSnippets';
import {
  SOUND_CUE_STORAGE_KEY,
  loadSoundCueEnabled,
  playCue,
  saveSoundCueEnabled,
} from './soundCue';
import {
  deriveSessionWorktreePath,
  formatWorktreeSlug,
  resolveEffectiveWorktreePath,
} from './worktreePath';
import {
  LAYOUT_STORAGE_KEY,
  flushPersistedLayout,
  gitBranchCacheKey,
  loadPersistedLayout,
  useAppStore,
} from '../state/useAppStore';

describe('worktreePath helpers', () => {
  it('derives linked worktree paths case-insensitively with Windows backslashes', () => {
    expect(
      deriveSessionWorktreePath(
        { cwd: 'C:\\Users\\Dev\\Agy-Mobile\\.worktrees\\Feat-UI\\' },
        'c:/users/dev/agy-mobile'
      )
    ).toBe('C:\\Users\\Dev\\Agy-Mobile\\.worktrees\\Feat-UI');

    // Nested subdirectory trims cleanly to the worktree root keeping native separators.
    expect(
      deriveSessionWorktreePath(
        { cwd: 'D:\\Repo\\.WORKTREES\\bugfix-42\\agy-desktop\\src' },
        'd:\\repo\\'
      )
    ).toBe('D:\\Repo\\.WORKTREES\\bugfix-42');

    // Main repo root and traversal segments are ignored.
    expect(deriveSessionWorktreePath({ cwd: 'C:\\Repo' }, 'c:/repo/')).toBeUndefined();
    expect(deriveSessionWorktreePath({ cwd: '/repo/.worktrees/..' }, '/repo')).toBeUndefined();

    // Explicit worktree_path wins verbatim (trimmed).
    expect(
      deriveSessionWorktreePath(
        { worktree_path: '  /ext/worktree-one  ', cwd: '/repo' },
        '/repo'
      )
    ).toBe('/ext/worktree-one');
  });

  it('resolves effective worktree for drafts while rejecting foreign project .worktrees', () => {
    expect(
      resolveEffectiveWorktreePath({
        session: null,
        projectRoot: 'C:\\RepoA',
        draftWorktreePath: 'c:/repoa/.worktrees/wt-alpha/sub',
      })
    ).toBe('c:/repoa/.worktrees/wt-alpha');

    expect(
      resolveEffectiveWorktreePath({
        session: null,
        projectRoot: 'C:\\RepoA',
        draftWorktreePath: 'C:\\RepoB\\.worktrees\\wt-beta',
      })
    ).toBeUndefined();

    // Active session takes precedence over stale draftWorktreePath.
    expect(
      resolveEffectiveWorktreePath({
        session: { cwd: '/repo' },
        projectRoot: '/repo',
        draftWorktreePath: '/repo/.worktrees/wt-alpha',
      })
    ).toBeUndefined();

    // External sibling draft worktree remains permitted.
    expect(
      resolveEffectiveWorktreePath({
        session: null,
        projectRoot: '/repo',
        draftWorktreePath: '/external/wt-custom',
      })
    ).toBe('/external/wt-custom');
  });

  it('formats concise worktree slugs across POSIX and Windows paths', () => {
    expect(formatWorktreeSlug('/workspace/agy-mobile/.worktrees/worktree-ui')).toBe('worktree-ui');
    expect(
      formatWorktreeSlug('/workspace/agy-mobile/.worktrees/worktree-ui', {
        stripWorktreePrefix: true,
      })
    ).toBe('ui');
    expect(formatWorktreeSlug('C:\\Repo\\.worktrees\\fix-win\\nested')).toBe('fix-win');
    expect(formatWorktreeSlug('/external/review-copy/')).toBe('review-copy');
    expect(formatWorktreeSlug('')).toBe('');
  });
});

describe('promptSnippets store', () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it('loads curated defaults and supports persisted CRUD and reset', () => {
    const initial = loadPromptSnippets();
    expect(initial.map((s) => s.trigger)).toEqual(DEFAULT_PROMPT_SNIPPETS.map((s) => s.trigger));

    expect(normalizeSnippetTrigger(' /My Review_01! ')).toBe('my-review_01');

    const added = upsertPromptSnippet({
      trigger: '/Perf Check',
      title: '性能排查',
      body: 'Inspect {{project}} on {{branch}}',
    });
    expect(added[0].trigger).toBe('perf-check');
    expect(loadPromptSnippets().some((s) => s.trigger === 'perf-check')).toBe(true);

    expect(() =>
      upsertPromptSnippet({ trigger: 'logout', title: 'bad', body: 'blocked' })
    ).toThrow();
    expect(() =>
      upsertPromptSnippet({ trigger: 'perf-check', title: 'dup', body: 'conflict' })
    ).toThrow();

    const edited = upsertPromptSnippet({
      id: added[0].id,
      trigger: 'perf-check',
      title: '性能复核',
      body: 'Updated body',
    });
    expect(edited.find((s) => s.id === added[0].id)?.title).toBe('性能复核');

    // Deleting every snippet keeps an explicit empty array rather than re-seeding defaults.
    let remaining = edited;
    for (const item of edited) {
      remaining = deletePromptSnippet(item.id, remaining);
    }
    expect(localStorage.getItem(PROMPT_SNIPPETS_STORAGE_KEY)).toBe('[]');
    expect(loadPromptSnippets()).toEqual([]);

    expect(resetPromptSnippets().length).toBe(DEFAULT_PROMPT_SNIPPETS.length);
  });

  it('expands template variables in a single pass', () => {
    const expanded = expandPromptSnippet(
      'Project={{project}} Branch={{ BRANCH }} Dir={{cwd}} Date={{date}} Unknown={{keep}}',
      {
        project: 'tern',
        branch: 'feat/{{cwd}}',
        cwd: '/work/tern',
        date: new Date(2026, 11, 11),
      }
    );
    expect(expanded).toBe(
      'Project=tern Branch=feat/{{cwd}} Dir=/work/tern Date=2026-12-11 Unknown={{keep}}'
    );
  });
});

describe('soundCue', () => {
  const originalAudioContext = (window as unknown as { AudioContext?: unknown }).AudioContext;

  beforeEach(() => {
    localStorage.clear();
  });

  afterEach(() => {
    (window as unknown as { AudioContext?: unknown }).AudioContext = originalAudioContext;
  });

  it('persists opt-in preference and degrades silently when disabled, muted, or unsupported', () => {
    expect(loadSoundCueEnabled()).toBe(false);
    expect(playCue('completed')).toBe(false);

    saveSoundCueEnabled(true);
    expect(localStorage.getItem(SOUND_CUE_STORAGE_KEY)).toBe('true');
    expect(loadSoundCueEnabled()).toBe(true);

    (window as unknown as { AudioContext?: unknown }).AudioContext = undefined;
    expect(playCue('completed')).toBe(false);
    expect(playCue('approval', { enabled: true, muted: true })).toBe(false);
  });

  it('synthesizes Web Audio oscillator notes when enabled', () => {
    const start = vi.fn();
    const stop = vi.fn();
    const resume = vi.fn().mockResolvedValue(undefined);
    class FakeAudioContext {
      state = 'suspended';
      currentTime = 1.25;
      destination = {};
      resume = resume;
      createOscillator() {
        return {
          type: 'sine',
          frequency: { setValueAtTime: vi.fn() },
          connect: vi.fn(),
          disconnect: vi.fn(),
          start,
          stop,
          onended: null as null | (() => void),
        };
      }
      createGain() {
        return {
          gain: {
            setValueAtTime: vi.fn(),
            linearRampToValueAtTime: vi.fn(),
            exponentialRampToValueAtTime: vi.fn(),
          },
          connect: vi.fn(),
          disconnect: vi.fn(),
        };
      }
    }

    (window as unknown as { AudioContext?: unknown }).AudioContext = FakeAudioContext;
    expect(playCue('completed', { enabled: true })).toBe(true);
    expect(playCue('failed', { enabled: true })).toBe(true);
    expect(playCue('approval', { enabled: true })).toBe(true);
    expect(resume).toHaveBeenCalledTimes(3);
    expect(start).toHaveBeenCalledTimes(6);
    expect(stop).toHaveBeenCalledTimes(6);
  });
});

describe('useAppStore Wave 3 core layer', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.restoreAllMocks();
    vi.useFakeTimers();
  });

  afterEach(() => {
    flushPersistedLayout();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('clamps persisted layout values and debounces updates to tern:layout:v1', () => {
    localStorage.setItem(
      LAYOUT_STORAGE_KEY,
      JSON.stringify({
        sidebarWidth: 999,
        rightPaneWidth: 50,
        terminalHeight: 300.6,
        sidebarOpen: false,
        rightPaneOpen: false,
        rightPaneTab: 'invalid-tab',
      })
    );
    expect(loadPersistedLayout()).toEqual({
      sidebarWidth: 420,
      rightPaneWidth: 280,
      terminalHeight: 301,
      sidebarOpen: false,
      rightPaneOpen: false,
      rightPaneTab: 'diff',
    });

    vi.spyOn(useAppStore.getState(), 'refreshRightPane').mockResolvedValue(undefined);
    useAppStore.getState().setSidebarWidth(310);
    useAppStore.getState().setSidebarCollapsed(true);
    useAppStore.getState().setRightPaneFilesSubTab('git', { openPane: true });
    expect(useAppStore.getState().rightPaneFilesSubTab).toBe('git');
    expect(useAppStore.getState().rightPaneTab).toBe('files');

    vi.advanceTimersByTime(160);
    expect(loadPersistedLayout()).toMatchObject({
      sidebarWidth: 310,
      sidebarOpen: false,
      rightPaneOpen: true,
      rightPaneTab: 'files',
    });
  });

  it('scopes gitBranchCacheKey by worktree and patches main-repo project summary after gitCheckout', async () => {
    expect(gitBranchCacheKey('local', 'proj_1')).toBe('local::proj_1');
    expect(gitBranchCacheKey('local', 'proj_1', 'C:\\Repo\\.worktrees\\UI\\')).toBe(
      'local::proj_1::wt::c:/repo/.worktrees/ui'
    );

    const checkoutSpy = vi.spyOn(bridgeClient, 'gitCheckout').mockResolvedValue({
      branch: 'feat/w3',
      status: {
        branch: 'feat/w3',
        ahead: 0,
        behind: 0,
        dirty_count: 2,
        staged: [{ path: 'a.ts', status: 'M', staged: true, additions: 1, deletions: 0 }],
        unstaged: [{ path: 'b.ts', status: 'M', staged: false, additions: 2, deletions: 1 }],
        untracked: [],
        total_additions: 3,
        total_deletions: 1,
      },
    });
    const listBranchesSpy = vi.spyOn(bridgeClient, 'listGitBranches').mockResolvedValue({
      current: 'feat/w3',
      detached: false,
      branches: [{ name: 'feat/w3', short_hash: '1234567', upstream: '', current: true }],
    });
    vi.spyOn(useAppStore.getState(), 'refreshRightPane').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'showNativeNotification').mockResolvedValue(undefined);

    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: null,
      draftProjectId: 'proj_1',
      draftWorktreePath: null,
      servers: [
        {
          id: 'local',
          isLocal: true,
          name: 'PC',
          baseUrl: 'http://127.0.0.1:18787',
          remoteUrl: '',
          token: 'tok',
          bypassProxy: true,
          pairingUri: '',
          connectionState: 'connected',
          latencyMs: 1,
          platform: 'linux',
          info: null,
          proxyStatus: null,
          lastAckedSeq: 0,
          error: null,
        },
      ],
      projectsByServer: {
        local: [
          {
            id: 'proj_1',
            name: 'agy-mobile',
            path: '/repo/agy-mobile',
            git_branch: 'dev',
            dirty_count: 0,
            active_sessions: 0,
          },
        ],
      },
      sessionsByServer: { local: [] },
      gitBranchesByProject: {},
    });

    // Main-repo checkout patches Sidebar project summary inline.
    const okMain = await useAppStore.getState().gitCheckout({ branch: 'feat/w3' }, 'proj_1');
    expect(okMain).toBe(true);
    expect(useAppStore.getState().projectsByServer.local[0]).toMatchObject({
      git_branch: 'feat/w3',
      dirty_count: 2,
    });
    expect(useAppStore.getState().gitBranchesByProject['local::proj_1']?.current).toBe('feat/w3');

    // Draft worktree checkout forwards worktree_path, uses isolated cache key, and leaves main summary intact.
    checkoutSpy.mockResolvedValueOnce({
      branch: 'wt/branch',
      status: {
        branch: 'wt/branch',
        ahead: 0,
        behind: 0,
        dirty_count: 5,
        staged: [],
        unstaged: [],
        untracked: [],
        total_additions: 0,
        total_deletions: 0,
      },
    });
    listBranchesSpy.mockResolvedValueOnce({
      current: 'wt/branch',
      detached: false,
      branches: [{ name: 'wt/branch', short_hash: '7654321', upstream: '', current: true }],
    });
    useAppStore.setState({ draftWorktreePath: '/repo/agy-mobile/.worktrees/wt-1' });
    const okWt = await useAppStore.getState().gitCheckout({ branch: 'wt/branch' }, 'proj_1');
    expect(okWt).toBe(true);
    expect(checkoutSpy).toHaveBeenLastCalledWith(
      expect.objectContaining({ id: 'local' }),
      'proj_1',
      { branch: 'wt/branch', worktree_path: '/repo/agy-mobile/.worktrees/wt-1' }
    );
    expect(useAppStore.getState().projectsByServer.local[0]).toMatchObject({
      git_branch: 'feat/w3',
      dirty_count: 2,
    });
    expect(
      useAppStore.getState().gitBranchesByProject[
        gitBranchCacheKey('local', 'proj_1', '/repo/agy-mobile/.worktrees/wt-1')
      ]?.current
    ).toBe('wt/branch');
  });
});
