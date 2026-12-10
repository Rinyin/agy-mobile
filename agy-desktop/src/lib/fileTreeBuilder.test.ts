import { describe, expect, it } from 'vitest';
import type { GitDiffFile, GitStatusResponse } from '../types/models';
import {
  buildChangedFileTree,
  buildDiffFilesTree,
  collectDirPaths,
  groupGitStatusByBucket,
  normalizeChangeStatus,
} from './fileTreeBuilder';

describe('fileTreeBuilder', () => {
  it('compresses top-level and nested single-child directory chains and aggregates stats', () => {
    const tree = buildChangedFileTree([
      { path: 'src/components/modals/WorktreeModal.tsx', status: 'A', bucket: 'staged', additions: 120, deletions: 0 },
      { path: 'src/components/modals/ServerModals.tsx', status: 'M', bucket: 'unstaged', additions: 18, deletions: 4 },
      { path: 'src/index.ts', status: 'M', bucket: 'unstaged', additions: 2, deletions: 1 },
      { path: 'README.md', status: 'M', bucket: 'unstaged', additions: 5, deletions: 2 },
    ]);

    expect(tree).toHaveLength(2);
    expect(tree[0].kind).toBe('dir');
    if (tree[0].kind !== 'dir') return;
    expect(tree[0].name).toBe('src');
    expect(tree[0].fileCount).toBe(3);
    expect(tree[0].additions).toBe(140);
    expect(tree[0].deletions).toBe(5);

    // Nested single-child chain `components` -> `modals` must compress too.
    const nested = tree[0].children[0];
    expect(nested.kind).toBe('dir');
    if (nested.kind !== 'dir') return;
    expect(nested.name).toBe('components/modals');
    expect(nested.path).toBe('src/components/modals');
    expect(nested.fileCount).toBe(2);
    expect(nested.children.map((c) => c.name)).toEqual(['ServerModals.tsx', 'WorktreeModal.tsx']);

    expect(tree[1]).toMatchObject({ kind: 'file', name: 'README.md', status: 'M' });
    expect(collectDirPaths(tree)).toEqual(['src', 'src/components/modals']);
  });

  it('leaves nested directories uncompressed when compress is false', () => {
    const tree = buildChangedFileTree(
      [{ path: './src\\components\\modals\\A.tsx', status: '??', additions: 10, deletions: 0 }],
      { compress: false }
    );
    expect(collectDirPaths(tree)).toEqual(['src', 'src/components', 'src/components/modals']);
  });

  it('normalizes status badges and merges vs separates duplicate bucket entries', () => {
    expect(normalizeChangeStatus('??')).toBe('?');
    expect(normalizeChangeStatus('A', 'untracked')).toBe('?');
    expect(normalizeChangeStatus('R100')).toBe('R');
    expect(normalizeChangeStatus('D')).toBe('D');
    expect(normalizeChangeStatus('MM')).toBe('M');

    const merged = buildChangedFileTree([
      { path: 'app.ts', status: 'M', bucket: 'staged', additions: 4, deletions: 1 },
      { path: 'app.ts', status: 'M', bucket: 'unstaged', additions: 3, deletions: 2 },
    ]);
    expect(merged).toHaveLength(1);
    expect(merged[0]).toMatchObject({
      kind: 'file',
      bucket: 'staged',
      buckets: ['staged', 'unstaged'],
      additions: 7,
      deletions: 3,
    });

    const separate = buildChangedFileTree(
      [
        { path: 'app.ts', status: 'M', bucket: 'unstaged', additions: 3, deletions: 2 },
        { path: 'app.ts', status: 'M', bucket: 'staged', additions: 4, deletions: 1 },
      ],
      { separateBuckets: true }
    );
    expect(separate).toHaveLength(2);
    expect(separate.map((n) => (n.kind === 'file' ? n.bucket : ''))).toEqual(['staged', 'unstaged']);
  });

  it('groups GitStatusResponse by bucket and tags untracked diff entries', () => {
    const status: GitStatusResponse = {
      branch: 'dev',
      ahead: 1,
      behind: 0,
      staged: [{ path: 'pkg/a.go', status: 'M', staged: true, additions: 5, deletions: 1 }],
      unstaged: [{ path: 'pkg/b.go', status: 'D', staged: false, additions: 0, deletions: 9 }],
      untracked: [{ path: 'notes/new.md', status: '?', staged: false, additions: 12, deletions: 0 }],
      total_additions: 17,
      total_deletions: 10,
    };
    const grouped = groupGitStatusByBucket(status);
    expect(grouped.staged[0]).toMatchObject({ kind: 'dir', name: 'pkg', fileCount: 1 });
    expect(grouped.unstaged[0]).toMatchObject({ kind: 'dir', name: 'pkg', deletions: 9 });
    expect(grouped.untracked[0]).toMatchObject({ kind: 'dir', name: 'notes', additions: 12 });

    const diffFiles: GitDiffFile[] = [
      { path: 'notes/new.md', oldPath: null, status: 'A', additions: 12, deletions: 0, hunks: [], rawPatch: '' },
    ];
    const diffTree = buildDiffFilesTree(diffFiles, {
      staged: false,
      untrackedPaths: new Set(['notes/new.md']),
    });
    const dir = diffTree[0];
    expect(dir.kind).toBe('dir');
    if (dir.kind === 'dir') {
      expect(dir.children[0]).toMatchObject({ kind: 'file', status: '?', bucket: 'untracked' });
    }
  });
});
