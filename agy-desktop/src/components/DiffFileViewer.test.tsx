import { useState } from 'react';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../state/useAppStore';
import type { GitDiffFile } from '../types/models';
import { parseUnifiedDiff } from '../utils/diffParser';
import { DiffFileViewer, type DiffViewMode } from './DiffFileViewer';
import { DiffInspector } from './DiffInspector';
import { FilesGitInspector } from './FilesGitInspector';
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

    const linkedRow = screen.getByTestId('worktree-row-fix-ui');
    fireEvent.click(within(linkedRow).getByRole('button', { name: /New thread here/i }));
    expect(startNewDraft).toHaveBeenCalledWith({
      projectId: 'p1',
      worktreePath: '/repo/.worktrees/fix-ui',
      focusComposer: true,
    });
    expect(onClose).toHaveBeenCalled();
  });
});
