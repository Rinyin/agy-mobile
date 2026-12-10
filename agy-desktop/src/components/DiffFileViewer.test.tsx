import { useState } from 'react';
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { gitBranchCacheKey, useAppStore } from '../state/useAppStore';
import type { GitDiffFile } from '../types/models';
import { parseUnifiedDiff } from '../utils/diffParser';
import { DiffFileViewer, type DiffViewMode } from './DiffFileViewer';
import { DiffInspector } from './DiffInspector';
import { FilesGitInspector, formatCommitTimestamp } from './FilesGitInspector';
import { WorktreeModal } from './modals/WorktreeModal';

const SAMPLE_DIFF = [
  'diff --git a/src/auth.ts b/src/auth.ts',
  '--- a/src/auth.ts',
  '+++ b/src/auth.ts',
  '@@ -40,4 +40,5 @@ export function verifyToken(raw: string) {',
  '   const trimmed = raw.trim();',
  '-  const timeout = 1000;',
  '+  const timeout = 3000;',
  '   if (!trimmed) return false;',
  '+  return trimmed.length > 8;',
  ' }',
].join('\n');

function getSampleFile(): GitDiffFile {
  return parseUnifiedDiff(SAMPLE_DIFF)[0];
}

function StatefulViewer({
  file,
  isUntracked,
  onInsertLineRef,
}: {
  file: GitDiffFile;
  isUntracked?: boolean;
  onInsertLineRef?: (ref: string) => void;
}) {
  const [mode, setMode] = useState<DiffViewMode>('unified');
  return (
    <DiffFileViewer
      file={file}
      mode={mode}
      onModeChange={setMode}
      isUntracked={isUntracked}
      onInsertLineRef={onInsertLineRef ? (ref) => onInsertLineRef(ref) : undefined}
    />
  );
}

describe('DiffFileViewer, DiffInspector, FilesGitInspector & WorktreeModal', () => {
  const initialActions = (() => {
    const s = useAppStore.getState();
    return {
      loadCommitDiff: s.loadCommitDiff,
      loadGitBranches: s.loadGitBranches,
      gitStage: s.gitStage,
      gitUnstage: s.gitUnstage,
      gitDiscard: s.gitDiscard,
      startNewDraft: s.startNewDraft,
      loadWorktrees: s.loadWorktrees,
    };
  })();

  beforeEach(() => {
    useAppStore.getState().dispose();
    useAppStore.setState(initialActions);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('toggles between unified and split view modes, highlights word-level spans, and collapses card', () => {
    const file = getSampleFile();
    render(<StatefulViewer file={file} />);

    const card = screen.getByTestId('diff-file-card');
    expect(card).toHaveAttribute('data-diff-mode', 'unified');
    expect(screen.getAllByTestId('unified-diff-row').length).toBeGreaterThan(0);

    // Bounded word-level LCS marks only the changed literals `1000` and `3000`.
    const marks = Array.from(card.querySelectorAll('mark[data-word-changed="true"]')).map(
      (el) => el.textContent
    );
    expect(marks).toEqual(['1000', '3000']);

    fireEvent.click(screen.getByRole('button', { name: 'Split diff' }));
    expect(card).toHaveAttribute('data-diff-mode', 'split');
    expect(screen.getAllByTestId('split-diff-row').length).toBeGreaterThan(0);

    fireEvent.click(screen.getByRole('button', { name: 'Toggle diff for src/auth.ts' }));
    expect(screen.queryByTestId('split-diff-row')).toBeNull();
  });

  it('shows Untracked badge, binary safe card, and line-count fold button for large patches', () => {
    const untrackedFile: GitDiffFile = {
      ...getSampleFile(),
      path: 'src/new-helper.ts',
      status: '?',
    };
    const { rerender } = render(<DiffFileViewer file={untrackedFile} mode="unified" />);
    expect(screen.getByTestId('untracked-badge')).toHaveTextContent('Untracked');

    const binaryFile: GitDiffFile = {
      path: 'assets/logo.png',
      oldPath: null,
      status: 'A',
      additions: 0,
      deletions: 0,
      hunks: [],
      rawPatch: 'diff --git a/assets/logo.png b/assets/logo.png\nBinary files /dev/null and b/assets/logo.png differ',
    };
    rerender(<DiffFileViewer file={binaryFile} mode="unified" />);
    expect(screen.getByTestId('diff-binary-card')).toBeInTheDocument();

    const bigFile: GitDiffFile = {
      path: 'src/big.ts',
      oldPath: null,
      status: 'M',
      additions: 20,
      deletions: 0,
      hunks: [
        {
          header: '@@ -1,0 +1,20 @@',
          lines: [
            { type: 'header', oldLineNumber: null, newLineNumber: null, content: '@@ -1,0 +1,20 @@' },
            ...Array.from({ length: 20 }, (_, i) => ({
              type: 'add' as const,
              oldLineNumber: null,
              newLineNumber: i + 1,
              content: `export const v${i + 1} = ${i + 1};`,
            })),
          ],
        },
      ],
      rawPatch: '',
    };
    rerender(<DiffFileViewer file={bigFile} mode="unified" maxInitialLines={6} />);
    const expandBtn = screen.getByRole('button', { name: /Show all 21 lines/i });
    expect(expandBtn).toBeInTheDocument();
    fireEvent.click(expandBtn);
    expect(screen.queryByRole('button', { name: /Show all 21 lines/i })).toBeNull();
    expect(screen.getAllByTestId('unified-diff-row')).toHaveLength(20);
  });

  it('inserts @path:L42 on click and @path:L42-L44 (plus reverse range) on Shift-click', () => {
    const file = getSampleFile();
    const onInsert = vi.fn();
    render(<StatefulViewer file={file} onInsertLineRef={onInsert} />);

    fireEvent.click(screen.getByRole('button', { name: 'Reference src/auth.ts line 41' }));
    expect(onInsert).toHaveBeenLastCalledWith('@src/auth.ts:L41');

    fireEvent.click(screen.getByRole('button', { name: 'Reference src/auth.ts line 43' }), {
      shiftKey: true,
    });
    expect(onInsert).toHaveBeenLastCalledWith('@src/auth.ts:L41-L43');

    fireEvent.click(screen.getByRole('button', { name: 'Reference src/auth.ts line 40' }), {
      shiftKey: true,
    });
    expect(onInsert).toHaveBeenLastCalledWith('@src/auth.ts:L40-L41');
  });

  it('wires DiffInspector truncated banner, unified/split toggle, line refs, hunk keyboard nav, and lazy observer', () => {
    const observeMock = vi.fn();
    class MockIntersectionObserver {
      observe = observeMock;
      disconnect = vi.fn();
      unobserve = vi.fn();
    }
    vi.stubGlobal('IntersectionObserver', MockIntersectionObserver);

    const manyFiles: GitDiffFile[] = Array.from({ length: 9 }, (_, i) => ({
      ...getSampleFile(),
      path: `src/mod/file${i}.ts`,
    }));

    useAppStore.setState({
      activeServerId: 'local',
      demoMode: false,
      rightPaneWidth: 520,
      diffStaged: false,
      diffViewMode: 'unified',
      gitDiffTruncated: true,
      diffFiles: manyFiles,
      selectedDiffPath: 'src/mod/file0.ts',
      gitStatus: {
        branch: 'dev',
        ahead: 0,
        behind: 0,
        staged: [],
        unstaged: manyFiles.map((f) => ({
          path: f.path,
          status: 'M',
          staged: false,
          additions: f.additions,
          deletions: f.deletions,
        })),
        untracked: [{ path: 'src/untracked.ts', status: '?', staged: false, additions: 0, deletions: 0 }],
        total_additions: 18,
        total_deletions: 9,
      },
    });

    render(<DiffInspector />);
    expect(screen.getByTestId('diff-truncated-banner')).toBeInTheDocument();
    expect(screen.getByTestId('diff-file-tree')).toBeInTheDocument();
    expect(screen.getByTestId('untracked-badge')).toBeInTheDocument();
    // Selected file0 mounts immediately; remaining files subscribe lazily with IntersectionObserver.
    expect(observeMock).toHaveBeenCalled();

    // Clicking line number in mounted card pushes pendingComposerInsert ref & toast.
    fireEvent.click(screen.getByRole('button', { name: 'Reference src/mod/file0.ts line 41' }));
    expect(useAppStore.getState().pendingComposerInsert?.text).toBe('@src/mod/file0.ts:L41');

    // Keyboard `]` navigates hunks while filter input ignores it.
    const inspector = screen.getByTestId('diff-inspector');
    fireEvent.keyDown(inspector, { key: ']' });
    expect(screen.getByText('1/9')).toBeInTheDocument();
    const filterInput = screen.getByLabelText('Filter changed files');
    fireEvent.keyDown(filterInput, { key: ']' });
    expect(screen.getByText('1/9')).toBeInTheDocument();
    fireEvent.keyDown(inspector, { key: ']', isComposing: true });
    expect(screen.getByText('1/9')).toBeInTheDocument();

    // Unified -> Split updates store mode.
    fireEvent.click(screen.getByRole('button', { name: 'Split diff' }));
    expect(useAppStore.getState().diffViewMode).toBe('split');
  });

  it('supports inline two-step discard confirmation, commit diff click, and WorktreeModal actions', () => {
    const loadCommitDiff = vi.fn().mockResolvedValue(null);
    const gitDiscard = vi.fn().mockResolvedValue(true);
    const startNewDraft = vi.fn();
    const loadWorktrees = vi.fn().mockResolvedValue([]);
    const onOpenWorktrees = vi.fn();

    useAppStore.setState({
      activeServerId: 'srv_1',
      demoMode: false,
      projectsByServer: {
        srv_1: [
          { id: 'p1', name: 'tern', path: '/repo', git_branch: 'dev', dirty_count: 1, active_sessions: 0 },
        ],
      },
      selectedProjectFilter: 'p1',
      draftProjectId: 'p1',
      gitStatus: {
        branch: 'dev',
        ahead: 0,
        behind: 0,
        staged: [],
        unstaged: [{ path: 'src/a.ts', status: 'M', staged: false, additions: 2, deletions: 1 }],
        untracked: [],
        total_additions: 2,
        total_deletions: 1,
      },
      gitBranchesByProject: {
        'srv_1::p1': {
          current: 'dev',
          detached: false,
          branches: [{ name: 'dev', short_hash: 'abc1234', upstream: '', current: true }],
        },
      },
      gitLog: [
        { hash: 'abc1234567890', short_hash: 'abc1234', author: 'Dev', date: '2m ago', message: 'feat: test' },
      ],
      worktreesByProject: {
        'srv_1::p1': [
          {
            path: '/repo',
            slug: 'main',
            branch: 'dev',
            head: 'abc1234567890',
            is_main: true,
            managed: false,
            locked: false,
            dirty: false,
            dirty_count: 0,
          },
          {
            path: '/repo/.worktrees/fix-ui',
            slug: 'fix-ui',
            branch: 'tern/fix-ui',
            head: 'def5678901234',
            is_main: false,
            managed: true,
            locked: false,
            dirty: true,
            dirty_count: 2,
          },
        ],
      },
      loadCommitDiff,
      loadGitBranches: vi.fn().mockResolvedValue(null),
      gitDiscard,
      startNewDraft,
      loadWorktrees,
    });

    render(<FilesGitInspector onOpenWorktrees={onOpenWorktrees} />);
    fireEvent.click(screen.getByRole('button', { name: /^Git/i }));

    // Two-step inline discard guard.
    fireEvent.click(screen.getByRole('button', { name: 'Discard src/a.ts' }));
    expect(gitDiscard).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'Confirm' }));
    expect(gitDiscard).toHaveBeenCalledWith({ paths: ['src/a.ts'] }, 'p1');

    // Click commit row triggers loadCommitDiff.
    fireEvent.click(screen.getByRole('button', { name: /abc1234/i }));
    expect(loadCommitDiff).toHaveBeenCalledWith('abc1234567890', 'p1');

    // Worktrees button delegates modal open to parent.
    fireEvent.click(screen.getByRole('button', { name: /Worktrees/i }));
    expect(onOpenWorktrees).toHaveBeenCalledWith('p1');

    // WorktreeModal disables removing main worktree and launches draft in linked worktreePath.
    const onClose = vi.fn();
    render(<WorktreeModal open projectId="p1" onClose={onClose} />);
    const mainRow = screen.getByTestId('worktree-row-main');
    expect(within(mainRow).getByRole('button', { name: 'Remove worktree main' })).toBeDisabled();

    const refreshBtn = screen.getByRole('button', { name: 'Refresh worktrees' });
    expect(refreshBtn.className).toContain('whitespace-nowrap');
    expect(refreshBtn.className).toContain('shrink-0');

    const linkedRow = screen.getByTestId('worktree-row-fix-ui');
    const newThreadBtn = within(linkedRow).getByRole('button', { name: /在此新建会话/ });
    expect(newThreadBtn.className).toContain('whitespace-nowrap');
    expect(newThreadBtn.className).not.toContain('bg-[var(--ink-primary)]');
    expect(within(linkedRow).getByText('.worktrees/fix-ui')).toHaveAttribute(
      'title',
      '/repo/.worktrees/fix-ui'
    );

    fireEvent.click(newThreadBtn);
    expect(startNewDraft).toHaveBeenCalledWith({
      projectId: 'p1',
      worktreePath: '/repo/.worktrees/fix-ui',
      focusComposer: true,
    });
    expect(onClose).toHaveBeenCalled();
  });

  it('auto-renders Unified below 580px via ResizeObserver while preserving Split preference, then restores Split on widen', () => {
    const callbacks: ResizeObserverCallback[] = [];
    class MockResizeObserver {
      constructor(cb: ResizeObserverCallback) {
        callbacks.push(cb);
      }
      observe = vi.fn();
      disconnect = vi.fn();
      unobserve = vi.fn();
    }
    vi.stubGlobal('ResizeObserver', MockResizeObserver);

    const untrackedNew: GitDiffFile = parseUnifiedDiff(
      [
        'diff --git a/agy-desktop/src/components/modals/WorktreeModal.tsx b/agy-desktop/src/components/modals/WorktreeModal.tsx',
        'new file mode 100644',
        '--- /dev/null',
        '+++ b/agy-desktop/src/components/modals/WorktreeModal.tsx',
        '@@ -0,0 +1,2 @@',
        '+export const answer = 42;',
        '+export const ok = true;',
      ].join('\n')
    )[0];

    useAppStore.setState({
      activeServerId: 'local',
      demoMode: false,
      rightPaneWidth: 360,
      diffStaged: false,
      diffViewMode: 'split',
      diffFiles: [untrackedNew],
      selectedDiffPath: untrackedNew.path,
    });

    render(<DiffInspector />);

    const emitWidth = (width: number) => {
      act(() => {
        for (const cb of callbacks) {
          cb([{ contentRect: { width } } as ResizeObserverEntry], {} as ResizeObserver);
        }
      });
    };

    emitWidth(340);
    const card = screen.getByTestId('diff-file-card');
    expect(card).toHaveAttribute('data-diff-mode', 'unified');
    expect(card).toHaveAttribute('data-requested-diff-mode', 'split');
    expect(card).toHaveAttribute('data-auto-unified', 'true');
    expect(screen.getByTestId('auto-unified-badge')).toHaveTextContent('窄栏单栏');
    expect(useAppStore.getState().diffViewMode).toBe('split');
    expect(screen.getAllByTestId('unified-diff-row')).toHaveLength(2);
    // Narrow card header prioritizes basename while keeping full path in title.
    const toggleBtn = screen.getByRole('button', { name: `Toggle diff for ${untrackedNew.path}` });
    expect(toggleBtn).toHaveAttribute('title', untrackedNew.path);
    expect(toggleBtn).toHaveTextContent('WorktreeModal.tsx');
    expect(toggleBtn.textContent).not.toContain('agy-desktop/src/components/modals/');

    // Widening past 580px restores side-by-side Split mode automatically.
    emitWidth(620);
    expect(card).toHaveAttribute('data-diff-mode', 'split');
    expect(screen.queryByTestId('auto-unified-badge')).toBeNull();
    expect(screen.getAllByTestId('split-diff-row')).toHaveLength(2);
    expect(card).toHaveTextContent('export const answer = 42;');
  });

  it('syncs FilesGitInspector sub-tab from store, derives case-insensitive/draft worktree slugs, and formats relative commit dates', () => {
    const now = Date.parse('2026-12-11T12:00:00.000Z');
    vi.spyOn(Date, 'now').mockReturnValue(now);

    expect(formatCommitTimestamp('2026-12-11T11:59:40.000Z')).toBe('刚刚');
    expect(formatCommitTimestamp('2026-12-11T11:48:00.000Z')).toBe('12m ago');
    expect(formatCommitTimestamp('2026-12-11T10:00:00.000Z')).toBe('2h ago');
    expect(formatCommitTimestamp('2026-12-08T12:00:00.000Z')).toBe('3d ago');
    expect(formatCommitTimestamp('2m ago')).toBe('2m ago');

    const wtPath = 'c:\\Repo\\.worktrees\\win-polish';
    const branchKey = gitBranchCacheKey('srv_win', 'p_win', wtPath);
    const isoTwoHoursAgo = '2026-12-11T10:00:00.000Z';

    useAppStore.setState({
      activeServerId: 'srv_win',
      activeSessionId: 'sess_1',
      rightPaneFilesSubTab: 'git',
      demoMode: false,
      projectsByServer: {
        srv_win: [
          { id: 'p_win', name: 'Repo', path: 'C:\\Repo', git_branch: 'main', dirty_count: 0, active_sessions: 1 },
        ],
      },
      sessionsByServer: {
        srv_win: [
          {
            session_id: 'sess_1',
            project_id: 'p_win',
            cwd: `${wtPath}\\agy-desktop`,
            pool: 'standard',
            title: 'Win session',
            status: 'idle',
            model: 'm',
            thinking_level: 'low',
            mode: 'default',
            subagent_count: 0,
            running_subagent_count: 0,
            has_swarm: false,
            swarm_working_count: 0,
            swarm_member_count: 0,
            created_at: isoTwoHoursAgo,
            updated_at: isoTwoHoursAgo,
          },
        ],
      },
      gitStatus: {
        branch: 'tern/win-polish',
        ahead: 0,
        behind: 0,
        staged: [],
        unstaged: [],
        untracked: [],
        total_additions: 0,
        total_deletions: 0,
      },
      gitBranchesByProject: {
        [branchKey]: {
          current: 'tern/win-polish',
          detached: false,
          branches: [{ name: 'tern/win-polish', short_hash: '1111111', upstream: '', current: true }],
        },
      },
      gitLog: [
        { hash: '1111111222222', short_hash: '1111111', author: 'Dev', date: isoTwoHoursAgo, message: '' },
      ],
      loadGitBranches: vi.fn().mockResolvedValue(null),
    });

    render(<FilesGitInspector onOpenWorktrees={vi.fn()} />);

    // Opened straight into Git sub-tab via store state (Mod+Shift+G parity).
    const pill = screen.getByTestId('active-worktree-pill');
    expect(pill).toHaveTextContent('wt:win-polish');
    expect(pill).toHaveAttribute('title', wtPath);

    const timeEl = screen.getByText('2h ago');
    expect(timeEl).toHaveAttribute('title', isoTwoHoursAgo);
    expect(screen.getByText('(no message)')).toBeInTheDocument();

    // Draft worktree path also surfaces when no session is active.
    act(() => {
      useAppStore.setState({
        activeSessionId: null,
        draftProjectId: 'p_win',
        draftWorktreePath: 'C:\\Repo\\.worktrees\\draft-feat',
      });
    });
    expect(screen.getByTestId('active-worktree-pill')).toHaveTextContent('wt:draft-feat');
  });

  it('renders inline Stage/Unstage/two-step Discard with stopPropagation, hides when omitted/unsupported, and compacts badge below 400px', async () => {
    const file: GitDiffFile = { ...getSampleFile(), status: '?' };
    const parentClick = vi.fn();
    const onToggleCollapse = vi.fn();
    const onStage = vi.fn().mockResolvedValue(true);
    const onUnstage = vi.fn().mockResolvedValue(true);
    const onDiscard = vi.fn().mockResolvedValue(true);

    // 1. Omitted callbacks (commit / checkpoint previews) render zero quick-write buttons.
    const { rerender } = render(
      <DiffFileViewer file={file} mode="unified" containerWidth={520} />
    );
    expect(screen.queryByRole('button', { name: `Stage ${file.path}` })).toBeNull();
    expect(screen.queryByRole('button', { name: `Unstage ${file.path}` })).toBeNull();
    expect(screen.queryByRole('button', { name: `Discard ${file.path}` })).toBeNull();
    const wideBadge = screen.getByTestId('untracked-badge');
    expect(wideBadge).toHaveTextContent('Untracked');
    expect(wideBadge).toHaveAttribute('title', 'Untracked new file');

    // 2. Unstaged wide mode: Stage pill with label + two-step Discard auto-focusing 取消, never bubbling or collapsing.
    rerender(
      <div onClick={parentClick}>
        <DiffFileViewer
          file={file}
          mode="unified"
          containerWidth={520}
          onToggleCollapse={onToggleCollapse}
          onStageFile={onStage}
          onDiscardFile={onDiscard}
        />
      </div>
    );
    const stageBtn = screen.getByRole('button', { name: `Stage ${file.path}` });
    expect(stageBtn).toHaveTextContent('暂存');
    fireEvent.click(stageBtn);
    expect(onStage).toHaveBeenCalledWith(file.path);
    expect(parentClick).not.toHaveBeenCalled();
    expect(onToggleCollapse).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: `Discard ${file.path}` }));
    expect(onDiscard).not.toHaveBeenCalled();
    const cancelBtn = screen.getByRole('button', { name: '取消' });
    expect(document.activeElement).toBe(cancelBtn);
    fireEvent.click(cancelBtn);
    expect(onDiscard).not.toHaveBeenCalled();
    expect(screen.queryByRole('button', { name: '确认' })).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: `Discard ${file.path}` }));
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '确认' }));
    });
    expect(onDiscard).toHaveBeenCalledWith(file.path);
    expect(parentClick).not.toHaveBeenCalled();
    expect(onToggleCollapse).not.toHaveBeenCalled();

    // 3. Staged wide mode + narrow <400px compact icon-only pill and `新` untracked badge.
    rerender(
      <div onClick={parentClick}>
        <DiffFileViewer
          file={file}
          mode="unified"
          containerWidth={340}
          onStageFile={onStage}
          onUnstageFile={onUnstage}
        />
      </div>
    );
    const narrowBadge = screen.getByTestId('untracked-badge');
    expect(narrowBadge).toHaveTextContent('新');
    expect(narrowBadge).toHaveAttribute('title', 'Untracked new file');
    const narrowStage = screen.getByRole('button', { name: `Stage ${file.path}` });
    expect(narrowStage.textContent).toBe('');
    const narrowUnstage = screen.getByRole('button', { name: `Unstage ${file.path}` });
    expect(narrowUnstage.textContent).toBe('');
    fireEvent.click(narrowUnstage);
    expect(onUnstage).toHaveBeenCalledWith(file.path);
    expect(parentClick).not.toHaveBeenCalled();
  });

  it('wires DiffInspector inline git actions with effectiveWorktreePath and hides them when unsupported', async () => {
    const gitStage = vi.fn().mockResolvedValue(true);
    const gitUnstage = vi.fn().mockResolvedValue(true);
    const file = getSampleFile();
    const wtPath = '/repo/.worktrees/review-hdr';

    useAppStore.setState({
      activeServerId: 'srv_wt',
      activeSessionId: null,
      draftProjectId: 'p_wt',
      draftWorktreePath: wtPath,
      demoMode: false,
      diffStaged: false,
      diffFiles: [file],
      selectedDiffPath: file.path,
      projectsByServer: {
        srv_wt: [
          { id: 'p_wt', name: 'repo', path: '/repo', git_branch: 'dev', dirty_count: 1, active_sessions: 0 },
        ],
      },
      unsupportedCapabilitiesByServer: {},
      gitStage,
      gitUnstage,
    });

    const { rerender } = render(<DiffInspector />);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: `Stage ${file.path}` }));
    });
    expect(gitStage).toHaveBeenCalledWith({ paths: [file.path], worktree_path: wtPath }, 'p_wt');

    act(() => {
      useAppStore.setState({ diffStaged: true });
    });
    rerender(<DiffInspector />);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: `Unstage ${file.path}` }));
    });
    expect(gitUnstage).toHaveBeenCalledWith({ paths: [file.path], worktree_path: wtPath }, 'p_wt');

    act(() => {
      useAppStore.setState({ unsupportedCapabilitiesByServer: { srv_wt: { gitBranches: true } } });
    });
    rerender(<DiffInspector />);
    expect(screen.queryByRole('button', { name: `Unstage ${file.path}` })).toBeNull();
  });
});
